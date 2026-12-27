#!/usr/bin/env bash
# Copy the Windows VM installed on the PC (vm/win11.qcow2 + vm/vars.fd + vm/tpm/) into the app's
# private storage on the tablet. Files are streamed with `adb shell -T` into `run-as`, so there
# is no temporary copy on the (nearly full) tablet, and every file is checksum-verified.
# (`adb exec-in` truncates large streams; files pushed into Android/data are unreadable by the app.)
# Usage: scripts/deploy-vm-to-tablet.sh [name]
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
NAME=${1:-"Windows 11 Pro"}
ID=$(head -c4 /dev/urandom | od -An -tx1 | tr -d ' \n')
PKG=com.vmable.dev
DIR=files/vms/$ID
QIMG=${QIMG:-qemu-img}

# Sources (override to deploy another prepared VM, e.g. DISK=vm/pc-test/disk.qcow2 VARS=... TPM=...)
DISK=${DISK:-$R/vm/win11.qcow2}; VARS=${VARS:-$R/vm/vars.fd}; TPM=${TPM:-$R/vm/tpm}
[ -f "$DISK" ] || { echo "$DISK not found (run scripts/prepare-disk-from-wim.sh first)"; exit 1; }
if pgrep -f "name vmable-(install|pctest)" >/dev/null; then echo "A PC VM is still running; shut Windows down first"; exit 1; fi

FREE_KB=$(adb shell df -k /data | awk 'NR==2{print $4}')
# Decide compression up front (one conversion only: the PC disk may be nearly full too).
# Keep >= 6 GB free on the tablet for Windows to grow; otherwise store compressed (QEMU
# decompresses on read; clusters Windows rewrites are stored uncompressed).
COMPRESS=${COMPRESS:-auto}
if [ "$COMPRESS" = auto ]; then
  COMPRESS=0; [ $(( FREE_KB - 16 * 1024 * 1024 )) -lt $(( 6 * 1024 * 1024 )) ] && COMPRESS=1
fi
if [ -n "${PREBUILT:-}" ] && [ -f "$R/vm/deploy.qcow2" ]; then
  echo "Using prebuilt $R/vm/deploy.qcow2"
elif [ "$COMPRESS" = 1 ]; then
  rm -f "$R/vm/deploy.qcow2"
  echo "Tablet has $((FREE_KB / 1048576)) GB free: storing the image compressed"
  "$QIMG" convert -p -c -O qcow2 -o cluster_size=65536,lazy_refcounts=on "$DISK" "$R/vm/deploy.qcow2"
else
  rm -f "$R/vm/deploy.qcow2"
  "$QIMG" convert -p -O qcow2 -o cluster_size=65536,lazy_refcounts=on "$DISK" "$R/vm/deploy.qcow2"
fi
SIZE_KB=$(( $(stat -c %s "$R/vm/deploy.qcow2") / 1024 ))
# Internal snapshot of the freshly prepared disk: if first boot (specialize/OOBE) is interrupted,
# revert from the app (Hard disk -> Snapshots) instead of re-installing.
if [ "${SNAPSHOT:-1}" = 1 ] && ! "$QIMG" snapshot -l "$R/vm/deploy.qcow2" | grep -q prepared; then
  "$QIMG" snapshot -c prepared "$R/vm/deploy.qcow2"
fi
[ $(( FREE_KB - SIZE_KB )) -gt 1048576 ] || {
  echo "Not enough space on the tablet: image $((SIZE_KB / 1048576)) GB, free $((FREE_KB / 1048576)) GB"; exit 1; }

# EXTRA = additional VmConfig JSON fields, e.g. '"osFamily":"LINUX","osId":"ubuntu-desktop","nic":"VIRTIO"'
python3 -I - "$ID" "$NAME" "${CORES:-4}" "${MEM_MB:-4096}" "${DISK_GB:-64}" "${EXTRA:-}" > "$R/vm/config.json" <<'PY'
import json, sys, time
i, name, cores, mem, gb, extra = sys.argv[1:7]
cfg = {"id": i, "name": name, "cpuCores": int(cores), "memoryMb": int(mem), "diskFile": "disk.qcow2",
       "diskSizeGb": int(gb), "createdAt": int(time.time() * 1000)}
if extra.strip():
    cfg.update(json.loads("{" + extra + "}"))
print(json.dumps(cfg, indent=2))
PY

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

put "$VARS" "$DIR/vars.fd"
shopt -s nullglob
for f in "$TPM"/*; do put "$f" "$DIR/tpm/$(basename "$f")"; done
put "$R/vm/deploy.qcow2" "$DIR/disk.qcow2"
put "$R/vm/config.json" "$DIR/config.json"   # last: the app only lists complete VMs
echo "Deployed VM $ID ($NAME). Open VMable to start it."
