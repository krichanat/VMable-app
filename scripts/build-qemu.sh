#!/usr/bin/env bash
# Cross-compile QEMU (aarch64-softmmu + x86_64-softmmu, TCG) for Android aarch64.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TP=$ROOT/third_party
P=$TP/prefix
QSRC=${QSRC:-$ROOT/qemu}          # patched QEMU tree (copy of qemu-10.2.1 + our changes)
B=$TP/build/qemu${LTO:+-lto}
# no python3-venv/ensurepip on the host: system python + the venv's packages
export PYTHONPATH=$ROOT/tools/venv/lib/python3.14/site-packages
NDK=$("$ROOT/scripts/sdk")/ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64
export AR=$NDK/bin/llvm-ar NM=$NDK/bin/llvm-nm STRIP=$NDK/bin/llvm-strip RANLIB=$NDK/bin/llvm-ranlib
export OBJCOPY=$NDK/bin/llvm-objcopy
export PKG_CONFIG=/usr/bin/pkg-config PKG_CONFIG_LIBDIR=$P/lib/pkgconfig PKG_CONFIG_PATH=
mkdir -p $B && cd $B
if [ ! -f build.ninja ] || [ "${RECONF:-0}" = 1 ]; then
  $QSRC/configure \
    --cross-prefix=aarch64-linux-android- \
    --cc=$NDK/bin/aarch64-linux-android31-clang \
    --cxx=$NDK/bin/aarch64-linux-android31-clang++ \
    --host-cc=cc \
    --objcc=$NDK/bin/aarch64-linux-android31-clang \
    --extra-cflags="-O3 -march=armv8.4-a+crypto+i8mm+bf16+nosve -mtune=cortex-a720 -I$P/include" \
    --extra-ldflags="-L$P/lib -Wl,-z,max-page-size=16384" \
    --prefix=/ \
    --target-list=aarch64-softmmu,x86_64-softmmu \
    --without-default-features \
    --enable-tcg --enable-slirp --enable-pixman --enable-libusb --enable-fdt=internal \
    --enable-vnc --enable-tools --enable-attr --enable-vvfat --enable-tpm --enable-opengl --enable-virglrenderer \
    --disable-docs --disable-werror --disable-debug-info --enable-pie ${LTO:+--enable-lto}
fi
ninja qemu-system-aarch64 qemu-system-x86_64 qemu-img
ls -la qemu-system-aarch64 qemu-system-x86_64 qemu-img
# x86 guest firmware + option ROMs for the app (assets/firmware/x86 is gitignored, regenerated here)
PB=$QSRC/pc-bios; FX=$ROOT/android/app/src/main/assets/firmware/x86; mkdir -p $FX
for f in edk2-x86_64-code edk2-x86_64-secure-code edk2-i386-vars; do bzcat $PB/$f.fd.bz2 > $FX/$f.fd; done
cp $PB/bios-256k.bin $PB/vgabios-stdvga.bin $PB/kvmvapic.bin $PB/efi-e1000.rom $PB/efi-e1000e.rom $PB/efi-virtio.rom $PB/linuxboot_dma.bin $FX/
