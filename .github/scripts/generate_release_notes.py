#!/usr/bin/env python3
"""Generate categorized GitHub Release notes and Play Store What's New text.

Classifies PRs and commits using explicit PR labels first, then branch prefixes
(feat/, fix/, refactor/, perf/, ci/, chore/, dependabot/, etc.), conventional
commit prefixes, titles, and authors so releases avoid dumping changes into an
uncategorized bucket.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

PLAY_STORE_MAX_CHARS = 500
PLAY_FALLBACK = "Bug fixes, dependency updates, and stability improvements."

MERGE_PR_RE = re.compile(r"^Merge pull request #(\d+) from [^/]+/(.+)$")
SQUASH_PR_RE = re.compile(r"\(#(\d+)\)\s*$")
VERSION_TAG_RE = re.compile(r"^v\d+")
BOT_NOISE_RE = re.compile(r"^🤖\s+Updates\s+(screenshots|baselines|graphs|badging)", re.IGNORECASE)
LINE_BREAK_RE = re.compile(r"[\r\n\u0085\u2028\u2029]+")
MARKDOWN_ESCAPE_RE = re.compile(r"([\\`\[\]<>*_~&])")
BARE_URL_SCHEME_RE = re.compile(r"(https?)://", re.IGNORECASE)
BARE_WWW_RE = re.compile(r"\b(www)\.", re.IGNORECASE)

CATEGORY_ORDER = [
    ("features", "Features"),
    ("fixes", "Bug Fixes"),
    ("improvements", "Performance & Refactors"),
    ("translations", "Translations"),
    ("maintenance", "Maintenance & CI"),
    ("dependencies", "Dependencies"),
    ("other", "Other Changes"),
]

SKIP_LABELS = {"skip-changelog", "ignore-for-release", "no-changelog"}
DEP_LABELS = {"version update", "dependencies", "dependency", "deps"}
TRANSLATION_LABELS = {"translation", "translations", "i18n", "l10n"}
FEATURE_LABELS = {"feature", "enhancement", "feat"}
FIX_LABELS = {"bug", "fix", "bugfix"}
IMPROVEMENT_LABELS = {"performance", "perf", "refactor", "refactoring"}
MAINTENANCE_LABELS = {"ci", "chore", "documentation", "docs", "maintenance", "build", "test", "tests"}

TRANSLATION_BRANCH_PREFIXES = ("l10n_", "l10n/", "i18n/", "weblate/", "weblate-", "translation/")


@dataclass
class ChangeItem:
    title: str
    category: str
    pr_number: int | None = None
    author: str | None = None
    labels: set[str] = field(default_factory=set)


@dataclass
class GitCommit:
    sha: str
    parents: list[str]
    subject: str
    body: str
    author: str


def run_git(*args: str, strip: bool = True) -> str:
    result = subprocess.run(
        ["git", *args],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    return result.stdout.strip() if strip else result.stdout


def resolve_commit_sha(ref: str) -> str:
    return run_git("rev-parse", "--verify", f"{ref}^{{commit}}")


def _version_sort_key(tag: str) -> tuple[tuple[int, int | str], ...]:
    parts = re.split(r"(\d+)", tag)
    return tuple((0, int(part)) if part.isdigit() else (1, part) for part in parts)


def find_previous_tag(current_tag: str) -> str | None:
    """Find the nearest prior release tag on the first-parent lineage of current_tag.

    Excludes tags pointing to the exact same commit as current_tag, side-branch tags
    that are not on first-parent history, and -fdroid suffix tags.
    """
    current_commit = resolve_commit_sha(current_tag)
    raw_refs = run_git(
        "for-each-ref",
        "--format=%(refname:short)%00%(*objectname)%00%(objectname)%00",
        "refs/tags",
        strip=False,
    )
    tokens = raw_refs.split("\x00")
    tags_by_commit: dict[str, list[str]] = {}
    for index in range(0, len(tokens) - 2, 3):
        tag = tokens[index].strip()
        peeled = tokens[index + 1].strip()
        obj = tokens[index + 2].strip()
        commit_sha = peeled or obj
        if not tag or tag == current_tag or not commit_sha:
            continue
        if commit_sha == current_commit:
            continue
        if tag.endswith("-fdroid") or not VERSION_TAG_RE.match(tag):
            continue
        tags_by_commit.setdefault(commit_sha, []).append(tag)

    if not tags_by_commit:
        return None

    first_parents = run_git("rev-list", "--first-parent", current_commit).splitlines()
    for sha in first_parents[1:]:
        candidates = tags_by_commit.get(sha)
        if candidates:
            return max(candidates, key=_version_sort_key)
    return None


def validate_previous_tag(previous_tag: str, current_tag: str) -> str:
    prev_commit = resolve_commit_sha(previous_tag)
    curr_commit = resolve_commit_sha(current_tag)
    if prev_commit == curr_commit:
        raise ValueError(
            f"Previous tag '{previous_tag}' resolves to the same commit as '{current_tag}' ({curr_commit})"
        )
    return previous_tag


def _github_get_json(url: str, token: str) -> object | None:
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {token}",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "blocker-release-notes-generator",
    }
    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        print(f"Warning: GitHub API request failed ({url}): {exc}", file=sys.stderr)
        return None


def fetch_prs_for_commit(repo: str, commit_sha: str, token: str | None) -> list[dict]:
    if not token or not repo:
        return []
    url = f"https://api.github.com/repos/{repo}/commits/{commit_sha}/pulls"
    data = _github_get_json(url, token)
    if isinstance(data, list):
        return [item for item in data if isinstance(item, dict)]
    return []


def fetch_pr_metadata(repo: str, pr_number: int, token: str | None) -> dict | None:
    if not token or not repo:
        return None
    url = f"https://api.github.com/repos/{repo}/pulls/{pr_number}"
    data = _github_get_json(url, token)
    return data if isinstance(data, dict) else None


def resolve_verified_pr(
    repo: str,
    commit: GitCommit,
    hinted_pr_number: int | None,
    is_merge_commit: bool,
    token: str | None,
) -> dict | None:
    """Resolve a merged PR actually associated with this commit via GitHub API.

    Avoids trusting arbitrary (#N) references in commit subjects unless GitHub
    confirms the PR is merged and tied to this commit.
    """
    if not token or not repo:
        return None

    associated = [
        pr
        for pr in fetch_prs_for_commit(repo, commit.sha, token)
        if pr.get("merged_at")
    ]
    if associated:
        if hinted_pr_number is not None:
            for pr in associated:
                if pr.get("number") == hinted_pr_number:
                    return pr
        associated.sort(key=lambda pr: pr.get("merged_at") or "", reverse=True)
        return associated[0]

    # Only fall back to direct PR lookup for real merge commits and verify merge_commit_sha.
    if is_merge_commit and hinted_pr_number is not None:
        pr_data = fetch_pr_metadata(repo, hinted_pr_number, token)
        if (
            pr_data
            and pr_data.get("merged_at")
            and pr_data.get("merge_commit_sha") == commit.sha
        ):
            return pr_data

    return None


def parse_nul_git_log(raw: str) -> list[GitCommit]:
    commits: list[GitCommit] = []
    for record in raw.split("\x00"):
        if not record:
            continue
        # Body is placed last and split with maxsplit=4 so any \x1f inside the body is preserved.
        parts = record.split("\x1f", 4)
        if len(parts) != 5:
            continue
        sha, parents_str, subject, author, body = parts
        sha = sha.strip()
        if not sha:
            continue
        parents = [p for p in parents_str.strip().split(" ") if p]
        commits.append(
            GitCommit(
                sha=sha,
                parents=parents,
                subject=subject,
                body=body,
                author=author,
            )
        )
    return commits


def first_parent_commits(previous_tag: str | None, current_tag: str) -> list[GitCommit]:
    rev_range = f"{previous_tag}..{current_tag}" if previous_tag else current_tag
    raw = run_git(
        "log",
        "--first-parent",
        "-z",
        "--pretty=format:%H%x1f%P%x1f%s%x1f%an%x1f%b",
        rev_range,
        strip=False,
    )
    return parse_nul_git_log(raw)


def first_non_empty_line(text: str) -> str | None:
    for line in LINE_BREAK_RE.split(text):
        cleaned = line.strip()
        if cleaned:
            return cleaned
    return None


def merge_commit_first_child_subject(commit_hash: str) -> str | None:
    try:
        subject = run_git("log", "-1", "--pretty=format:%s", f"{commit_hash}^2")
        return subject or None
    except subprocess.CalledProcessError:
        return None


def infer_branch_category(branch: str) -> str | None:
    lower_branch = branch.lower()
    if lower_branch.startswith(("dependabot/", "renovate/")):
        return "dependencies"
    if lower_branch.startswith(TRANSLATION_BRANCH_PREFIXES):
        return "translations"
    if lower_branch.startswith(("feat/", "feature/")):
        return "features"
    if lower_branch.startswith(("fix/", "bugfix/", "hotfix/")):
        return "fixes"
    if lower_branch.startswith(("perf/", "refactor/")):
        return "improvements"
    if lower_branch.startswith(("ci/", "chore/", "docs/", "build/", "test/")):
        return "maintenance"
    return None


def classify(
    title: str,
    branch: str,
    labels: set[str],
    author: str | None,
) -> str | None:
    lower_labels = {label.lower() for label in labels}
    lower_author = (author or "").lower()
    lower_title = normalize_single_line(title).lower()

    # Tier 0: Exclusions always take highest precedence.
    if (
        (lower_labels & SKIP_LABELS)
        or BOT_NOISE_RE.match(title.strip())
        or lower_author == "github-actions[bot]"
    ):
        return None

    # Tier 1: Explicit PR labels always override branch, title, or author heuristics.
    # If multiple category labels are present (for example, an auto-applied branch label
    # plus a maintainer's later override label), prefer the label that does not merely echo
    # the branch prefix.
    label_categories: list[str] = []
    for cat, label_set in (
        ("fixes", FIX_LABELS),
        ("features", FEATURE_LABELS),
        ("improvements", IMPROVEMENT_LABELS),
        ("translations", TRANSLATION_LABELS),
        ("dependencies", DEP_LABELS),
        ("maintenance", MAINTENANCE_LABELS),
    ):
        if lower_labels & label_set:
            label_categories.append(cat)

    if label_categories:
        if len(label_categories) > 1:
            branch_cat = infer_branch_category(branch)
            non_branch = [c for c in label_categories if c != branch_cat]
            if non_branch:
                return non_branch[0]
        return label_categories[0]

    # Tier 2: Bot authors and branch prefixes.
    if "dependabot" in lower_author or "renovate" in lower_author:
        return "dependencies"
    if "weblate" in lower_author:
        return "translations"

    branch_category = infer_branch_category(branch)
    if branch_category is not None:
        return branch_category

    # Tier 3: Conventional Commit prefixes and dependency/translation title patterns.
    if re.match(r"^(chore|build|ci)\(deps(-dev)?\):", lower_title) or re.match(
        r"^deps(\([^)]+\))?:", lower_title
    ):
        return "dependencies"

    if (
        re.match(r"^(bump|update)\s+", lower_title)
        and (
            "from " in lower_title
            or " to " in lower_title
            or "dependency" in lower_title
            or "dependencies" in lower_title
            or "gradle" in lower_title
        )
        and not lower_title.startswith("bump versionname")
    ):
        return "dependencies"

    if "weblate" in lower_title or "translation" in lower_title:
        return "translations"

    if re.match(r"^feat(\(.+\))?:", lower_title):
        return "features"
    if re.match(r"^fix(\(.+\))?:", lower_title):
        return "fixes"
    if re.match(r"^(perf|refactor)(\(.+\))?:", lower_title):
        return "improvements"
    if (
        re.match(r"^(ci|chore|docs|build|test)(\(.+\))?:", lower_title)
        or lower_title.startswith("bump versionname")
    ):
        return "maintenance"

    # Tier 4: Fallback title-verb heuristics.
    if re.match(r"^(add|adopt|support|implement|introduce)\b", lower_title):
        return "features"
    if re.match(r"^(fix|handle|prevent|resolve|avoid|correct)\b", lower_title):
        return "fixes"
    if re.match(r"^(refactor|optimize|redesign|move|extract|improve|simplify|promote)\b", lower_title):
        return "improvements"
    if re.match(r"^(remove|clean|update\s+ci|update\s+docs|bump)\b", lower_title):
        return "maintenance"

    return "other"


def normalize_single_line(text: str) -> str:
    return re.sub(r"\s+", " ", LINE_BREAK_RE.sub(" ", text)).strip()


def escape_markdown(text: str) -> str:
    escaped = MARKDOWN_ESCAPE_RE.sub(r"\\\1", text)
    escaped = BARE_URL_SCHEME_RE.sub(r"\1\://", escaped)
    escaped = BARE_WWW_RE.sub(r"\1\.", escaped)
    if escaped and escaped[0] in "#+-":
        escaped = "\\" + escaped
    return escaped


def clean_title(title: str, strip_pr_suffix: bool = True) -> str:
    cleaned = normalize_single_line(title)
    if strip_pr_suffix:
        cleaned = SQUASH_PR_RE.sub("", cleaned).strip()
    cleaned = re.sub(
        r"^(feat|fix|perf|refactor|ci|chore|docs|build|test|deps)(\([^)]+\))?:\s*",
        "",
        cleaned,
        flags=re.IGNORECASE,
    )
    if cleaned and cleaned[0].islower():
        cleaned = cleaned[0].upper() + cleaned[1:]
    return cleaned.rstrip(".")


def collect_changes(repo: str, previous_tag: str | None, current_tag: str, token: str | None) -> list[ChangeItem]:
    items: list[ChangeItem] = []
    seen_prs: set[int] = set()

    for commit in first_parent_commits(previous_tag, current_tag):
        subject = normalize_single_line(commit.subject)
        if BOT_NOISE_RE.match(subject):
            continue

        is_merge_commit = len(commit.parents) >= 2
        hinted_pr_number: int | None = None
        verified_pr_number: int | None = None
        branch = ""
        title = subject
        author: str | None = None
        labels: set[str] = set()

        merge_match = MERGE_PR_RE.match(subject) if is_merge_commit else None
        if merge_match:
            hinted_pr_number = int(merge_match.group(1))
            branch = merge_match.group(2).strip()
            # GitHub populates merge commit bodies with the PR title; prefer that over ^2's tip commit.
            title = (
                first_non_empty_line(commit.body)
                or merge_commit_first_child_subject(commit.sha)
                or branch.split("/")[-1].replace("-", " ")
            )
        else:
            squash_match = SQUASH_PR_RE.search(subject)
            if squash_match:
                hinted_pr_number = int(squash_match.group(1))

        pr_data = resolve_verified_pr(
            repo=repo,
            commit=commit,
            hinted_pr_number=hinted_pr_number,
            is_merge_commit=merge_match is not None,
            token=token,
        )
        if pr_data is not None:
            pr_num = pr_data.get("number")
            if isinstance(pr_num, int):
                if pr_num in seen_prs:
                    continue
                seen_prs.add(pr_num)
                verified_pr_number = pr_num
            title = pr_data.get("title") or title
            branch = (pr_data.get("head") or {}).get("ref") or branch
            author = (pr_data.get("user") or {}).get("login")
            labels = {lbl["name"] for lbl in pr_data.get("labels", []) if "name" in lbl}

        category = classify(title=title, branch=branch, labels=labels, author=author or commit.author)
        if category is None:
            continue

        items.append(
            ChangeItem(
                title=clean_title(title, strip_pr_suffix=verified_pr_number is not None),
                category=category,
                pr_number=verified_pr_number,
                author=author,
                labels=labels,
            )
        )

    return items


def format_github_notes(items: list[ChangeItem], repo: str, previous_tag: str | None, current_tag: str) -> str:
    grouped: dict[str, list[ChangeItem]] = {key: [] for key, _ in CATEGORY_ORDER}
    for item in items:
        grouped[item.category].append(item)

    lines: list[str] = ["## What's Changed", ""]
    has_any = False
    for key, heading in CATEGORY_ORDER:
        bucket = grouped[key]
        if not bucket:
            continue
        has_any = True
        lines.append(f"### {heading}")
        for item in bucket:
            suffix_parts: list[str] = []
            if item.author:
                suffix_parts.append(f"by @{item.author}")
            if item.pr_number is not None:
                suffix_parts.append(f"in #{item.pr_number}")
            suffix = f" ({' '.join(suffix_parts)})" if suffix_parts else ""
            safe_title = escape_markdown(normalize_single_line(item.title))
            lines.append(f"- {safe_title}{suffix}")
        lines.append("")

    if not has_any:
        lines.append(f"- {PLAY_FALLBACK}")
        lines.append("")

    if repo and previous_tag:
        lines.append(f"**Full Changelog**: https://github.com/{repo}/compare/{previous_tag}...{current_tag}")

    return "\n".join(lines).strip() + "\n"


def format_play_whatsnew(items: list[ChangeItem]) -> str:
    user_bullets: list[str] = []
    for key in ("features", "fixes", "improvements"):
        for item in items:
            if item.category == key:
                user_bullets.append(f"- {normalize_single_line(item.title)}")

    if any(item.category == "translations" for item in items):
        user_bullets.append("- Updated translations")

    if not user_bullets:
        return PLAY_FALLBACK

    more_line = "- And more improvements..."
    selected: list[str] = []
    for index, bullet in enumerate(user_bullets):
        remaining = len(user_bullets) - index - 1
        candidate = "\n".join(selected + [bullet])
        if remaining > 0:
            budget_with_more = len(candidate) + 1 + len(more_line)
            if budget_with_more > PLAY_STORE_MAX_CHARS:
                if selected:
                    selected.append(more_line)
                else:
                    limit = PLAY_STORE_MAX_CHARS - len("...")
                    selected.append(bullet[:limit].rstrip() + "...")
                break
        elif len(candidate) > PLAY_STORE_MAX_CHARS:
            if selected:
                if len("\n".join(selected + [more_line])) <= PLAY_STORE_MAX_CHARS:
                    selected.append(more_line)
            else:
                limit = PLAY_STORE_MAX_CHARS - len("...")
                selected.append(bullet[:limit].rstrip() + "...")
            break
        selected.append(bullet)

    return "\n".join(selected)


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate categorized release notes.")
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""), help="owner/repo")
    parser.add_argument("--current-tag", default="HEAD", help="Current git tag or ref")
    parser.add_argument("--previous-tag", default="", help="Previous git tag (auto-detected if omitted)")
    parser.add_argument("--github-output", type=Path, required=True, help="Output file for GitHub Release markdown")
    parser.add_argument("--play-output", type=Path, required=True, help="Output file for Play Store whatsnew text")
    args = parser.parse_args()

    explicit_prev = args.previous_tag.strip()
    previous_tag = (
        validate_previous_tag(explicit_prev, args.current_tag)
        if explicit_prev
        else find_previous_tag(args.current_tag)
    )
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    items = collect_changes(args.repo, previous_tag, args.current_tag, token)

    github_notes = format_github_notes(items, args.repo, previous_tag, args.current_tag)
    play_notes = format_play_whatsnew(items)

    args.github_output.parent.mkdir(parents=True, exist_ok=True)
    args.github_output.write_text(github_notes, encoding="utf-8")

    args.play_output.parent.mkdir(parents=True, exist_ok=True)
    args.play_output.write_text(play_notes, encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
