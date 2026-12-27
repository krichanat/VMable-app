#!/usr/bin/env bash
# PC test of the fast USB disk NBD server (no tablet needed).
# Builds android/app/src/main/cpp/usbdisk.cpp for the PC with a file backend, then checks it
# with QEMU's own NBD client: handshake, size, aligned/unaligned reads and writes, flush,
# read-only mode, reconnects, and a 4 KiB-sector drive.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
W=$(mktemp -d)
trap 'kill $(jobs -p) 2>/dev/null || true; rm -rf "$W"' EXIT
# Host C++ compiler; without one, the NDK's clang builds a static x86_64 binary that runs on Linux.
if [ -z "${CXX:-}" ]; then
    if command -v g++ >/dev/null; then CXX="g++ -pthread"
    else
        SDK=$(sed -n 's/^sdk.dir=//p' "$ROOT/android/local.properties")
        NDK=$(ls -d "$SDK"/ndk/* | sort -V | tail -1)
        CXX="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++ --target=x86_64-linux-android33 -static"
    fi
fi
$CXX -DVMABLE_HOST_TEST -std=c++20 -O2 -Wall -Wextra -o "$W/srv" \
    "$ROOT/android/app/src/test-native/usbdisk_test.cpp" "$ROOT/android/app/src/main/cpp/usbdisk.cpp"
QIO=${QEMU_IO:-qemu-io}
QIMG=${QEMU_IMG:-qemu-img}
pass=0; fail() { echo "FAIL: $*"; exit 1; }; ok() { echo "ok: $*"; pass=$((pass+1)); }

start() {   # image socket bs [ro]
    "$W/srv" "$@" 2>"$W/srv.log" &
    SRV=$!
    for _ in $(seq 50); do [ -S "$2" ] && return; sleep 0.1; done
    fail "server did not start: $(cat "$W/srv.log")"
}
stop() { kill "$SRV"; wait "$SRV" 2>/dev/null || true; }
nbd() { echo "nbd+unix:///?socket=$1"; }

# --- 512-byte sectors, read-write ------------------------------------------------------------
head -c $((64 << 20)) /dev/urandom > "$W/disk.img"
cp "$W/disk.img" "$W/ref.img"
start "$W/disk.img" "$W/a.sock" 512
S=$(nbd "$W/a.sock")

size=$($QIMG info --output=json -f raw "$S" | python3 -c 'import json,sys;print(json.load(sys.stdin)["virtual-size"])')
[ "$size" = $((64 << 20)) ] && ok "size $size" || fail "size $size"

$QIMG compare -f raw -F raw "$S" "$W/ref.img" >/dev/null && ok "full read equals file" || fail "full read differs"

# writes: aligned big, unaligned small (QEMU must read-modify-write using our 512 B minimum), at the end
$QIO -f raw -c "write -P 0xab 1M 3M" -c "write -P 0xcd 12345 777" -c "write -P 0xef $(( (64<<20) - 4096 )) 4096" -c flush "$S" >/dev/null
python3 - "$W/ref.img" <<'PY'
import sys
with open(sys.argv[1], "r+b") as f:
    for off, n, b in ((1 << 20, 3 << 20, 0xab), (12345, 777, 0xcd), ((64 << 20) - 4096, 4096, 0xef)):
        f.seek(off); f.write(bytes([b]) * n)
PY
cmp "$W/disk.img" "$W/ref.img" && ok "writes (aligned, unaligned, last block) land exactly" || fail "write mismatch"
$QIO -f raw -c "read -P 0xcd 12345 777" "$S" | grep -q "read 777/777" && ok "unaligned read back" || fail "unaligned read"

# a big request (QEMU splits at our 32 MiB maximum)
$QIO -f raw -c "write -P 0x11 0 40M" -c "read -P 0x11 0 40M" "$S" | grep -q "read 41943040/41943040" && ok "40 MiB request" || fail "40 MiB request"

# out of range must fail, not hang
out=$($QIO -f raw -c "read 64M 4096" "$S" 2>&1 || true)
grep -qi "error\|Input/output\|Invalid\|out of range" <<<"$out" && ok "out-of-range read rejected" || fail "out-of-range: $out"

# reconnect many times (QEMU reconnects after hiccups)
for i in $(seq 20); do $QIO -f raw -c "read 0 512" "$S" >/dev/null || fail "reconnect $i"; done
ok "20 reconnects"
stop

# --- read-only -------------------------------------------------------------------------------
start "$W/disk.img" "$W/b.sock" 512 ro
out=$($QIO -f raw -c "write 0 512" "$(nbd "$W/b.sock")" 2>&1 || true)
if grep -qi "read-only\|Permission denied\|not permitted" <<<"$out"; then ok "read-only drive refuses writes"; else fail "read-only write accepted"; fi
stop

# --- 4 KiB sectors (many SSDs/enclosures) ----------------------------------------------------
cp "$W/disk.img" "$W/ref.img"
start "$W/disk.img" "$W/c.sock" 4096
$QIO -f raw -c "write -P 0x5a 1000 3000" -c flush "$(nbd "$W/c.sock")" >/dev/null
python3 -c "
import sys
with open('$W/ref.img','r+b') as f: f.seek(1000); f.write(b'\x5a'*3000)"
cmp "$W/disk.img" "$W/ref.img" && ok "4K-sector drive: unaligned write via read-modify-write" || fail "4K RMW"

echo "all $pass checks passed"
