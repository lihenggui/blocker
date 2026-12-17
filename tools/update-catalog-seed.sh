#!/bin/sh
set -eu

if [ "$#" -gt 1 ]; then
    echo "Usage: $0 [release-tag]" >&2
    exit 2
fi

repo=lihenggui/blocker-catalog
assets=$(CDPATH='' cd -- "$(dirname -- "$0")/../core/data/src/main" && pwd)/assets
mkdir -p "$assets"
work=$(mktemp -d "$assets/.catalog.XXXXXX")
trap 'rm -rf "$work"' EXIT
trap 'exit 1' HUP INT TERM

tag=${1:-latest}
if [ "$tag" = latest ]; then
    curl -fsSL --retry 3 "https://api.github.com/repos/$repo/releases/latest" -o "$work/release.json"
    tag=$(python3 -c 'import json, sys; print(json.load(sys.stdin)["tag_name"])' < "$work/release.json")
fi
case "$tag" in
    ''|*[!a-zA-Z0-9._-]*) echo "Invalid release tag: $tag" >&2; exit 2 ;;
esac
for asset in v2-catalog.json v2-rules.json.gz v2-components.jsonl.gz v2-icons.zip; do
    curl -fsSL --retry 3 "https://github.com/$repo/releases/download/$tag/$asset" -o "$work/$asset"
done

sdk_root="https://raw.githubusercontent.com/$repo/sdk-v2"
curl -fsSL --retry 3 "$sdk_root/manifest.json" -o "$work/sdk-manifest.json"
sdk_sha=$(python3 - "$work/sdk-manifest.json" <<'PY'
import json
import re
import sys
from pathlib import Path

raw = Path(sys.argv[1]).read_bytes()
if not (1 <= len(raw) <= 4096):
    raise ValueError(f"SDK manifest size out of range: {len(raw)}")
manifest = json.loads(raw.decode("utf-8"))
if not isinstance(manifest, dict) or set(manifest) != {"format", "sequence", "size", "sha256"}:
    raise ValueError(f"Unexpected SDK manifest fields: {sorted(manifest) if isinstance(manifest, dict) else type(manifest)}")
if type(manifest["format"]) is not int or manifest["format"] != 2:
    raise ValueError(f"Expected SDK catalog format 2, got {manifest['format']!r}")
MAX_LONG = (1 << 63) - 1
if type(manifest["sequence"]) is not int or not (1 <= manifest["sequence"] <= MAX_LONG):
    raise ValueError(f"Invalid SDK sequence: {manifest['sequence']!r}")
if type(manifest["size"]) is not int or not (1 <= manifest["size"] <= MAX_LONG):
    raise ValueError(f"Invalid SDK size: {manifest['size']!r}")
sha = manifest["sha256"]
if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-f]{64}", sha):
    raise ValueError(f"Invalid SDK sha256: {sha!r}")
print(sha)
PY
)
curl -fsSL --retry 3 "$sdk_root/rules/$sdk_sha.json" -o "$work/sdk-rules.json"

python3 - "$work" "$assets/catalog" "$assets/sdk" <<'PY'
import gzip
import hashlib
import json
import shutil
import sys
import zipfile
from pathlib import Path

work, catalog_dest, sdk_dest = map(Path, sys.argv[1:])
seed = work / "seed"
seed.mkdir()
manifest_file = seed / "catalog.json"
shutil.copyfile(work / "v2-catalog.json", manifest_file)
manifest = json.loads(manifest_file.read_bytes())
if manifest["format"] != 2:
    raise ValueError("Expected catalog format 2")


def is_icon(path):
    parts = path.split("/")
    return (
        len(parts) > 1 and parts[0] == "icon"
        and all(part not in ("", ".", "..") for part in parts)
        and "\\" not in path and "\x00" not in path
    )


def extract(source, path, entry):
    target = seed / path
    target.parent.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256()
    size = 0
    with target.open("xb") as output:
        while chunk := source.read(64 * 1024):
            size += len(chunk)
            if size > entry["size"]:
                raise ValueError(f"Size mismatch: {path}")
            digest.update(chunk)
            output.write(chunk)
    if size != entry["size"] or digest.hexdigest() != entry["sha256"]:
        raise ValueError(f"Size or SHA-256 mismatch: {path}")


entries = manifest["files"]
files = {entry["path"]: entry for entry in entries}
if [entry["path"] for entry in entries] != sorted(files):
    raise ValueError("Catalog paths must be sorted and unique")

for path in ("rules.json", "components.jsonl"):
    with gzip.open(work / f"v2-{path}.gz") as source:
        extract(source, path, files.pop(path))

with zipfile.ZipFile(work / "v2-icons.zip") as icons:
    for entry in icons.infolist():
        path = entry.filename
        if entry.is_dir() or not is_icon(path) or path not in files:
            raise ValueError(f"Unexpected icon: {path}")
        with icons.open(entry) as source:
            extract(source, path, files.pop(path))
if files:
    raise ValueError(f"Missing files: {', '.join(files)}")

sdk_manifest_bytes = (work / "sdk-manifest.json").read_bytes()
sdk_manifest = json.loads(sdk_manifest_bytes.decode("utf-8"))
sdk_rules_bytes = (work / "sdk-rules.json").read_bytes()
if len(sdk_rules_bytes) != sdk_manifest["size"] or hashlib.sha256(sdk_rules_bytes).hexdigest() != sdk_manifest["sha256"]:
    raise ValueError("SDK catalog size or SHA-256 mismatch")

sdk_seed = work / "sdk-seed"
sdk_seed.mkdir()
(sdk_seed / "manifest.json").write_bytes(sdk_manifest_bytes)
(sdk_seed / "rules.json").write_bytes(sdk_rules_bytes)

catalog_prev = work / "previous-catalog"
sdk_prev = work / "previous-sdk"
catalog_swapped = False
try:
    if catalog_dest.exists():
        catalog_dest.rename(catalog_prev)
    seed.rename(catalog_dest)
    catalog_swapped = True

    if sdk_dest.exists():
        sdk_dest.rename(sdk_prev)
    sdk_seed.rename(sdk_dest)
except BaseException:
    if sdk_prev.exists() and not sdk_dest.exists():
        sdk_prev.rename(sdk_dest)
    if catalog_swapped:
        if catalog_dest.exists():
            catalog_dest.rename(seed)
        if catalog_prev.exists():
            catalog_prev.rename(catalog_dest)
    elif catalog_prev.exists() and not catalog_dest.exists():
        catalog_prev.rename(catalog_dest)
    raise

print(f"Updated catalog seed to sequence {manifest['sequence']} ({len(entries)} payload files)")
print(f"Updated SDK catalog seed to sequence {sdk_manifest['sequence']} ({len(sdk_rules_bytes)} bytes)")
PY
