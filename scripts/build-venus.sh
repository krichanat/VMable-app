#!/usr/bin/env bash
# The GPU server for devices that Mesa has no driver for (Mali): Ubuntu's Mesa sends its Vulkan calls to it, it hands them to
# Android's own driver. The app starts it (GpuServer.kt); the other end is in scripts/build-mesa-native.sh.
#   scripts/build-venus.sh
# Source and patch come from scripts/build-gpu.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD TP=$PWD/third_party
export PATH=$ROOT/tools/host/usr/bin:$PATH
export PYTHONPATH=$(echo "$ROOT"/tools/venv/lib/python3.*/site-packages)
MESON="python3 -m mesonbuild.mesonmain"

B=$TP/build/virgl-vtest
[ -f "$B/build.ninja" ] || $MESON setup "$B" "$TP/src/virglrenderer-1.2.0" --cross-file "$TP/android-aarch64.cross" \
  --prefix="$TP/prefix-vtest" --libdir=lib --default-library=static --buildtype=release -Dplatforms=auto -Dvenus=true \
  -Dvulkan-dload=true -Drender-server-worker=thread -Dcheck-gl-errors=false -Dtests=false -Dvideo=false \
  "-Dc_args=-I$TP/android-compat" -Dc_link_args=-llog
ninja -C "$B"

# Programs, but named like libraries: Android only lets an app run what was installed as one.
STRIP=$(ls "${ANDROID_HOME:-$ROOT/../Android/Sdk}"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip | sort -V | tail -n 1)
J=android/app/src/main/jniLibs/arm64-v8a
mkdir -p "$J"
$STRIP -o "$J/libvirgl_test_server.so" "$B/vtest/virgl_test_server"
$STRIP -o "$J/libvirgl_render_server.so" "$B/server/virgl_render_server"
ls -la "$J"/libvirgl_*
