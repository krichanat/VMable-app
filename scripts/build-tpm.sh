#!/usr/bin/env bash
# Build OpenSSL (libcrypto) + libtpms (TPM 2.0 only) as static libraries for QEMU's
# in-process TPM backend.   Usage: scripts/build-tpm.sh android|host
set -euo pipefail
T=${1:?android or host}
ROOT=$(cd "$(dirname "$0")/.." && pwd); TP=$ROOT/third_party; SRC=$TP/src
export PATH=$ROOT/tools/venv/bin:$PATH
NDK=$("$ROOT/scripts/sdk")/ndk/29.0.14206865
J=$(nproc)
if [ "$T" = android ]; then
  P=$TP/prefix; B=$TP/build; CROSS="--cross-file $TP/android-aarch64.cross"
else
  P=$TP/prefix-host; B=$TP/build-host; CROSS=""
fi
mkdir -p "$B"

# ---- OpenSSL --------------------------------------------------------------------------
if [ ! -f "$B/.openssl.done" ]; then
  rm -rf "$B/openssl"; cp -a "$SRC/openssl-3.5.4" "$B/openssl"; cd "$B/openssl"
  if [ "$T" = android ]; then
    export ANDROID_NDK_ROOT=$NDK
    PATH=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH ./Configure android-arm64 -D__ANDROID_API__=31 \
      no-shared no-tests no-docs no-apps no-ui-console no-engine no-quic --prefix="$P" --libdir=lib \
      -march=armv8.4-a+crypto+nosve -Wl,-z,max-page-size=16384
    PATH=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH make -j$J build_libs
    PATH=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH make install_dev
  else
    ./Configure linux-x86_64 no-shared no-tests no-docs no-apps no-engine no-quic --prefix="$P" --libdir=lib
    make -j$J build_libs
    make install_dev
  fi
  touch "$B/.openssl.done"
fi

# ---- libtpms (meson build generated from src/Makefile.am, TPM2 only) -------------------
L=$B/libtpms-src
if [ ! -f "$B/.libtpms.done" ]; then
  rm -rf "$L" "$B/libtpms"; cp -a "$SRC/libtpms-0.10.1" "$L"
  python3 -I "$ROOT/scripts/gen-libtpms-meson.py" "$L"
  meson setup "$B/libtpms" "$L" $CROSS --prefix="$P" --libdir=lib --default-library=static --buildtype=release \
    -Dpkg_config_path="$P/lib/pkgconfig"
  meson compile -C "$B/libtpms"
  meson install -C "$B/libtpms"
  touch "$B/.libtpms.done"
fi
echo "TPM libs ready in $P"
