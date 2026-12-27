#!/usr/bin/env bash
# Builds Mesa (freedreno GL + Turnip Vulkan on Qualcomm's KGSL driver; Zink + Venus for a Mali, whose own driver
# a server in the app speaks to) for the native Ubuntu mode and stages it in vm/native/mesa-inst. With "push" it also installs it on the tablet.
#   scripts/build-mesa-native.sh [push]
# Needs: vm/native/sysroot (arm64 headers + libs), tools/host (flex, bison, glslang,
# wayland-scanner), tools/venv (meson, mako, pyyaml), clang + lld.
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
SRC=third_party/src/mesa-kgsl
REPO=https://github.com/lfdevs/mesa-for-android-container
COMMIT=cfd685a26d
BUILD=$ROOT/vm/native/mesa-build
INST=$ROOT/vm/native/mesa-inst

export PATH=$ROOT/tools/host/usr/bin:$PATH
export BISON_PKGDATADIR=$ROOT/tools/host/usr/share/bison M4=$ROOT/tools/host/usr/bin/m4
export PYTHONPATH=$(echo "$ROOT"/tools/venv/lib/python3.*/site-packages)
MESON="python3 -m mesonbuild.mesonmain"

[ -d $SRC ] || { git clone $REPO $SRC; git -C $SRC checkout -q $COMMIT; }
# Our changes live as patches in native/mesa; apply the ones the tree does not have yet.
for p in "$ROOT"/native/mesa/*.patch; do
  if git -C $SRC apply --reverse --check "$p" 2>/dev/null; then continue; fi
  git -C $SRC apply "$p"; echo "applied $(basename "$p")"
done

# gles1: nobody draws with it, but GTK asks for a configuration without naming an API, and OpenGL ES 1 is what that means.
# Plain ARMv8.0, for processors as old as the Cortex-A53 and A73 (Snapdragon 662 and 6s). Atomics choose at run time.
C="-march=armv8-a+crc -moutline-atomics -mtune=cortex-a720 -include $ROOT/native/mesa/older-glibc.h"
OPTIONS=(-Dbuildtype=release -Db_ndebug=true -Dstrip=true -Dc_args="$C" -Dcpp_args="$C -stdlib=libstdc++"
    -Dplatforms=x11,wayland -Dgallium-drivers=freedreno,zink -Dvulkan-drivers=freedreno,virtio
    -Dfreedreno-kmds=kgsl -Degl=enabled -Dgbm=enabled -Dgles1=enabled -Dgles2=enabled
    -Dglx=dri -Dglvnd=enabled -Dllvm=disabled -Dlibunwind=disabled -Dvalgrind=disabled
    -Dlmsensors=disabled -Dgallium-va=disabled -Dtermux-va-bridge=disabled
    -Dtermux-va-wayland-shim=disabled -Dvideo-codecs= -Dgallium-mediafoundation=disabled
    -Ddisplay-info=disabled -Dintel-rt=disabled -Dmicrosoft-clc=disabled -Dbuild-tests=false -Dtools=)
if [ ! -f "$BUILD/build.ninja" ]; then
  mkdir -p "$BUILD"; sed "s|@SDK@|$(scripts/sdk)|; s|@ROOT@|$ROOT|" native/aarch64-glibc.ini >"$BUILD.ini"
  $MESON setup "$BUILD" $SRC --cross-file "$BUILD.ini" --prefix=/opt/vmable/mesa --libdir=lib "${OPTIONS[@]}"
elif [ "${OPTIONS[*]}" != "$(cat "$BUILD/options.txt" 2>/dev/null)" ]; then
  $MESON configure "$BUILD" "${OPTIONS[@]}"
fi
echo "${OPTIONS[*]}" >"$BUILD/options.txt"
ninja -C "$BUILD"
DESTDIR=$INST $MESON install -C "$BUILD" --no-rebuild --quiet

M=$INST/opt/vmable/mesa
find "$M" ! -type d \( -name '*.pc' -o -name 'libarchive*' -o -name 'libxml2*' \) -delete
for d in "$M/bin" "$M/include" "$M/share/wayland-protocols" "$M/share/pkgconfig"; do
  [ -d "$d" ] && find "$d" -delete
done
cp -r native/mesa/root/. "$INST/"      # loader config that puts this Mesa before Ubuntu's
cp -L vm/native/sysroot/usr/lib/aarch64-linux-gnu/libxcb-keysyms.so.1 "$M/lib/"     # Vulkan wants it; Ubuntu Desktop has none
# The same driver for programs of Flatpak, whose own only knows Linux's Adreno driver: an extension that Flatpak looks for
# by the name "host". It points at /opt/vmable, which our bwrap shows to every program.
X=$INST/var/lib/flatpak/extension/org.freedesktop.Platform.GL.host/aarch64/1.4
[ -d "$X" ] && find "$X" -depth -delete
mkdir -p "$X"/{lib,glvnd/egl_vendor.d,vulkan/icd.d}
for l in "$M"/lib/lib{GLX_mesa,EGL_mesa,gbm,xcb-keysyms}.so.? "$M"/lib/lib{gallium-,vulkan_}*.so; do ln -s "/opt/vmable/mesa/lib/${l##*/}" "$X/lib/"; done
cp native/mesa/root/etc/glvnd/egl_vendor.d/*.json "$X/glvnd/egl_vendor.d/"
cp native/mesa/root/etc/vulkan/icd.d/*.json "$X/vulkan/icd.d/"
echo "staged: $(du -sh "$INST" | cut -f1) in $INST"

if [ "${1:-}" = push ]; then
  # Ubuntu's tar removes a file before it writes a new one: what runs keeps the old.
  tar -C "$INST" -cf - --owner=0 --group=0 etc opt usr var | UENV=VMABLE_ROOT=1 scripts/ush -i 'umask 022; tar -xf - -C / && ldconfig'
  echo pushed
fi
