#!/usr/bin/env bash
# Cross-compile QEMU dependencies for Android aarch64 (API 31) into third_party/prefix.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TP=$ROOT/third_party
SRC=$TP/src
B=$TP/build
P=$TP/prefix
CROSS=$TP/android-aarch64.cross
# a venv that was moved has the old path in its scripts: run meson through python instead
export PYTHONPATH=$ROOT/tools/venv/lib/python3.14/site-packages
MESON="python3 -m mesonbuild.mesonmain"
export PATH=$ROOT/tools/venv/bin:$PATH
NDK=$("$ROOT/scripts/sdk")/ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64
export CC=$NDK/bin/aarch64-linux-android31-clang CXX=$NDK/bin/aarch64-linux-android31-clang++
export AR=$NDK/bin/llvm-ar RANLIB=$NDK/bin/llvm-ranlib STRIP=$NDK/bin/llvm-strip
export CFLAGS="-O2 -fPIC -march=armv8.4-a+crypto+i8mm+bf16+nosve -mtune=cortex-a720" LDFLAGS="-Wl,-z,max-page-size=16384"
export PKG_CONFIG_LIBDIR=$P/lib/pkgconfig PKG_CONFIG_PATH=
JOBS=$(nproc)
mkdir -p $B $P

stamp() { [ -f $B/.$1.done ]; }
done_() { touch $B/.$1.done; }

if ! stamp libffi; then
  rm -rf $B/libffi && mkdir -p $B/libffi && cd $B/libffi
  $SRC/libffi-3.5.2/configure --host=aarch64-linux-android --prefix=$P --disable-shared --enable-static --disable-docs
  make -j$JOBS && make install || exit 1; done_ libffi
fi

if ! stamp pcre2; then
  rm -rf $B/pcre2 && mkdir -p $B/pcre2 && cd $B/pcre2
  $SRC/pcre2-10.46/configure --host=aarch64-linux-android --prefix=$P --disable-shared --enable-static
  make -j$JOBS && make install && done_ pcre2
fi

if ! stamp glib; then
  rm -rf $B/glib
  $MESON setup $B/glib $SRC/glib-2.86.3 --cross-file $CROSS --prefix=$P --default-library=static \
    --buildtype=release -Dtests=false -Dintrospection=disabled -Dnls=disabled -Dselinux=disabled \
    -Dxattr=false -Dlibmount=disabled -Dman-pages=disabled -Ddocumentation=false -Dsysprof=disabled \
    -Dglib_debug=disabled -Dglib_assert=false -Dglib_checks=false --wrap-mode=default
  $MESON compile -C $B/glib && $MESON install -C $B/glib || exit 1; done_ glib
fi

if ! stamp pixman; then
  rm -rf $B/pixman
  $MESON setup $B/pixman $SRC/pixman-0.46.4 --cross-file $CROSS --prefix=$P --default-library=static \
    --buildtype=release -Dtests=disabled -Ddemos=disabled -Dgtk=disabled -Dlibpng=disabled -Da64-neon=enabled
  $MESON compile -C $B/pixman && $MESON install -C $B/pixman || exit 1; done_ pixman
fi

if ! stamp slirp; then
  # VMable: DNS servers from a file the app writes (Android has no /etc/resolv.conf)
  grep -q VMABLE_RESOLV_CONF $SRC/libslirp-v4.9.1/src/slirp.c ||
    patch -d $SRC/libslirp-v4.9.1 -p1 < $ROOT/patches/libslirp-4.9.1-vmable.patch || exit 1
  rm -rf $B/slirp
  $MESON setup $B/slirp $SRC/libslirp-v4.9.1 --cross-file $CROSS --prefix=$P --default-library=static --buildtype=release
  $MESON compile -C $B/slirp && $MESON install -C $B/slirp || exit 1; done_ slirp
fi

if ! stamp libusb; then
  rm -rf $B/libusb && mkdir -p $B/libusb && cd $B/libusb
  # --disable-udev: on Android devices are opened from fds handed over by UsbManager (libusb_wrap_sys_device)
  $SRC/libusb-1.0.29/configure --host=aarch64-linux-android --prefix=$P --disable-shared --enable-static --disable-udev
  make -j$JOBS && make install || exit 1; done_ libusb
fi
echo "deps OK -> $P"
