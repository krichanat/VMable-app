#!/bin/bash
# Build vmrun (native/vmrun/vmrun.c): the runtime that runs the Ubuntu userland inside the app.
#   scripts/build-vmrun.sh        -> main jniLibs (release) + debug jniLibs (loads files/native/vmrun if present)
#   scripts/build-vmrun.sh push   -> also put the current build on the device, no APK install needed
#   scripts/build-vmrun.sh try    -> only native/build/vmrun, for the test machine (scripts/dev/arm.py vmrun)
set -euo pipefail
cd "$(dirname "$0")/.."
SDK=$("$(dirname "$(readlink -f "$0")")/sdk")
BIN=$(ls -d "$SDK"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64/bin | sort -V | tail -1)
OUT=native/build
mkdir -p $OUT android/app/src/main/jniLibs/arm64-v8a android/app/src/debug/jniLibs/arm64-v8a

build() { # output base extra...
    local out=$1 base=$2; shift 2
    "$BIN/clang" --target=aarch64-linux-android33 -O2 -Wall -Wextra -Wframe-larger-than=1536 \
        -ffreestanding -nostdlib -static -fno-pic -fno-stack-protector -fno-asynchronous-unwind-tables \
        -mgeneral-regs-only -mno-outline-atomics -Wl,--image-base=$base -Wl,-z,max-page-size=16384 -Wl,-z,norelro \
        -Wl,--build-id=none "$@" native/vmrun/vmrun.c -o "$out"
}
build $OUT/vmrun 0x200000000
[ "${1:-}" = try ] && exit
build $OUT/vmrun-debug 0x210000000 '-DDEV_OVERRIDE="/data/data/com.vmable.dev/files/native/vmrun"'
"$BIN/llvm-strip" -o android/app/src/main/jniLibs/arm64-v8a/libvmrun.so $OUT/vmrun
"$BIN/llvm-strip" -o android/app/src/debug/jniLibs/arm64-v8a/libvmrun.so $OUT/vmrun-debug
ls -l $OUT
if [ "${1:-}" = push ]; then
    scripts/nsh.py -i 'mkdir -p native && cat > native/vmrun.new && mv native/vmrun.new native/vmrun' < $OUT/vmrun
fi
