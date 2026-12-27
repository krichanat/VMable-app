#!/usr/bin/env bash
# Native x86-64 build of the patched QEMU (used on the PC to pre-install Windows with the
# exact same machine model as the tablet).
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd); TP=$ROOT/third_party; SRC=$TP/src; B=$TP/build-host; P=$TP/prefix-host
export PATH=$ROOT/tools/venv/bin:$PATH
export PKG_CONFIG_LIBDIR=$P/lib/pkgconfig:$P/lib/x86_64-linux-gnu/pkgconfig PKG_CONFIG_PATH=
export CFLAGS="-O2 -fPIC"
J=$(nproc); mkdir -p $B $P
st(){ [ -f $B/.$1.done ]; }; dn(){ touch $B/.$1.done; }
if ! st libffi; then rm -rf $B/libffi; mkdir -p $B/libffi; cd $B/libffi
  $SRC/libffi-3.5.2/configure --prefix=$P --libdir=$P/lib --disable-shared --enable-static --disable-docs; make -j$J; make install; dn libffi; fi
if ! st pcre2; then rm -rf $B/pcre2; mkdir -p $B/pcre2; cd $B/pcre2
  $SRC/pcre2-10.46/configure --prefix=$P --libdir=$P/lib --disable-shared --enable-static; make -j$J; make install; dn pcre2; fi
if ! st glib; then rm -rf $B/glib
  meson setup $B/glib $SRC/glib-2.86.3 --prefix=$P --libdir=lib --default-library=static --buildtype=release \
   -Dtests=false -Dintrospection=disabled -Dnls=disabled -Dselinux=disabled -Dxattr=false -Dlibmount=disabled \
   -Dman-pages=disabled -Ddocumentation=false -Dsysprof=disabled
  meson compile -C $B/glib; meson install -C $B/glib; dn glib; fi
if ! st pixman; then rm -rf $B/pixman
  meson setup $B/pixman $SRC/pixman-0.46.4 --prefix=$P --libdir=lib --default-library=static --buildtype=release -Dtests=disabled -Ddemos=disabled -Dgtk=disabled -Dlibpng=disabled
  meson compile -C $B/pixman; meson install -C $B/pixman; dn pixman; fi
if ! st slirp; then rm -rf $B/slirp
  meson setup $B/slirp $SRC/libslirp-v4.9.1 --prefix=$P --libdir=lib --default-library=static --buildtype=release
  meson compile -C $B/slirp; meson install -C $B/slirp; dn slirp; fi
mkdir -p $B/qemu; cd $B/qemu
if [ ! -f build.ninja ] || [ "${RECONF:-0}" = 1 ]; then
  $ROOT/qemu/configure --prefix=$P --target-list=aarch64-softmmu --without-default-features \
    --enable-tcg --enable-slirp --enable-pixman --enable-fdt=internal --enable-vnc --enable-tools --enable-tpm --enable-vvfat \
    --disable-docs --disable-werror --static=no 2>/dev/null || \
  $ROOT/qemu/configure --prefix=$P --target-list=aarch64-softmmu --without-default-features \
    --enable-tcg --enable-slirp --enable-pixman --enable-fdt=internal --enable-vnc --enable-tools --enable-tpm --enable-vvfat \
    --disable-docs --disable-werror
fi
ninja qemu-system-aarch64 qemu-img
ls -la qemu-system-aarch64
