#!/bin/bash
# Build native/bench/gpubench for Android ($OUT/gpubench.android) and for Ubuntu ($OUT/gpubench.ubuntu):  scripts/gpubench.sh OUT
cd "$(dirname "$0")/.." || exit; OUT=$1; mkdir -p "$OUT"
NDK=$(ls -d $("$(dirname "$(readlink -f "$0")")/sdk")/ndk/* | tail -1) B=toolchains/llvm/prebuilt/linux-x86_64
for t in 0 1 2 3 4 5 6 7; do
    "$NDK/shader-tools/linux-x86_64/glslc" -O --target-env=vulkan1.1 -DT=$t -mfmt=num -o "$OUT/spv$t" native/bench/gpubench.comp || exit
    echo "static const uint32_t spv$t[] = {"; cat "$OUT/spv$t"; echo "};"
done >"$OUT/gpubench.h"
"$NDK/$B/bin/aarch64-linux-android33-clang" -O2 -I"$OUT" native/bench/gpubench.c -o "$OUT/gpubench.android" &&
mkdir -p "$OUT/inc" && cp -r "$NDK/$B/sysroot/usr/include/vulkan" "$NDK/$B/sysroot/usr/include/vk_video" "$OUT/inc/" &&
scripts/gcc-arm64 -O2 -I"$OUT" -I"$OUT/inc" native/bench/gpubench.c -o "$OUT/gpubench.ubuntu"
