#!/usr/bin/env bash
# Patches an x86_64 Android AVD ramdisk.img with Magisk natively on Linux x86_64.
# Usage: patch-avd-magisk.sh <input-ramdisk.img> <output-ramdisk.img> <magisk.apk>

set -euo pipefail

if [ "$#" -ne 3 ]; then
  echo "Usage: $0 <input-ramdisk.img> <output-ramdisk.img> <magisk.apk>" >&2
  exit 2
fi

INPUT_RAMDISK="$(realpath "$1")"
OUTPUT_RAMDISK="$(realpath -m "$2")"
MAGISK_APK="$(realpath "$3")"

WORKDIR="$(mktemp -d)"
trap 'rm -rf "$WORKDIR"' EXIT

unzip -oq "$MAGISK_APK" \
  'lib/x86_64/libmagiskboot.so' \
  'lib/x86_64/libmagiskinit.so' \
  'lib/x86_64/libmagisk.so' \
  'lib/x86_64/libinit-ld.so' \
  -d "$WORKDIR"

MAGISKBOOT="$WORKDIR/lib/x86_64/libmagiskboot.so"
MAGISKINIT="$WORKDIR/lib/x86_64/libmagiskinit.so"
MAGISK="$WORKDIR/lib/x86_64/libmagisk.so"
INIT_LD="$WORKDIR/lib/x86_64/libinit-ld.so"
chmod +x "$MAGISKBOOT"

cd "$WORKDIR"
"$MAGISKBOOT" decompress "$INPUT_RAMDISK" ramdisk.cpio
cp ramdisk.cpio ramdisk.cpio.orig

"$MAGISKBOOT" compress=xz "$MAGISK" magisk.xz
"$MAGISKBOOT" compress=xz "$INIT_LD" init-ld.xz

cat > config <<'EOF'
KEEPVERITY=true
KEEPFORCEENCRYPT=true
RECOVERYMODE=false
PREINITDEVICE=metadata
EOF

"$MAGISKBOOT" cpio ramdisk.cpio \
  "add 0750 init $MAGISKINIT" \
  "mkdir 0750 overlay.d" \
  "mkdir 0750 overlay.d/sbin" \
  "add 0644 overlay.d/sbin/magisk.xz magisk.xz" \
  "add 0644 overlay.d/sbin/init-ld.xz init-ld.xz" \
  "patch" \
  "backup ramdisk.cpio.orig" \
  "mkdir 000 .backup" \
  "add 000 .backup/.magisk config"

mkdir -p "$(dirname "$OUTPUT_RAMDISK")"
"$MAGISKBOOT" compress=lz4_legacy ramdisk.cpio "$OUTPUT_RAMDISK"
echo "Patched ramdisk written to $OUTPUT_RAMDISK"
