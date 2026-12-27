#!/usr/bin/env bash
# Create a Windows 11 VM directly on the tablet: empty 64 GB QCOW2, Secure Boot vars, and the
# unattended installer ISO attached. Everything is streamed into the app's private storage and
# checksum-verified. Then press "Start Windows" in the app.
# Usage: scripts/tablet-new-vm.sh [name] [cores] [memMB]
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
NAME=${1:-"Windows 11 Pro"}
CORES=${2:-6}
MEM=${3:-4096}
ISO=$R/images/Win11_24H2_Pro_ARM64_en-us_unattend.iso
PKG=com.vmable.dev
ID=$(head -c4 /dev/urandom | od -An -tx1 | tr -d ' \n')
DIR=files/vms/$ID
APPDIR=/data/user/0/$PKG/$DIR
QIMG=${QIMG:-qemu-img}

[ -f "$ISO" ] || { echo "missing $ISO"; exit 1; }
FREE_KB=$(adb shell df -k /data | awk 'NR==2{print $4}')
ISO_KB=$(( $(stat -c %s "$ISO") / 1024 ))
[ $(( FREE_KB - ISO_KB )) -gt $(( 24 * 1024 * 1024 )) ] || {
  echo "Need ISO + ~24 GB for Windows; only $((FREE_KB / 1048576)) GB free"; exit 1; }

TMPD=$(mktemp -d)
trap 'rm -rf "$TMPD"' EXIT
"$QIMG" create -q -f qcow2 -o cluster_size=65536,lazy_refcounts=on "$TMPD/disk.qcow2" 64G
printf '{\n  "id": "%s",\n  "name": "%s",\n  "cpuCores": %s,\n  "memoryMb": %s,\n  "diskFile": "disk.qcow2",\n  "diskSizeGb": 64,\n  "installIso": "%s/installer.iso",\n  "createdAt": %s\n}\n' \
  "$ID" "$NAME" "$CORES" "$MEM" "$APPDIR" "$(date +%s000)" > "$TMPD/config.json"

adb shell am force-stop $PKG
adb shell "run-as $PKG mkdir -p $DIR/tpm"
put() { # put <local file> <path relative to app data dir>
  local want got
  want=$(md5sum "$1" | cut -d' ' -f1)
  adb shell -T "run-as $PKG sh -c 'cat > $2'" < "$1"
  got=$(adb shell "run-as $PKG md5sum $2" | cut -d' ' -f1)
  [ "$want" = "$got" ] || { echo "checksum mismatch for $2"; exit 1; }
  echo "ok  $2"
}
put "$R/firmware/vmable-vars-ms.fd" "$DIR/vars.fd"
put "$TMPD/disk.qcow2" "$DIR/disk.qcow2"
put "$ISO" "$DIR/installer.iso"
put "$TMPD/config.json" "$DIR/config.json"   # last: the app only lists complete VMs
echo "Created VM $ID ($NAME, $CORES vCPU, $MEM MB). Start it from the app."
