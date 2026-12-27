#!/usr/bin/env bash
# Recreate the patched source trees from upstream releases + patches/ (run once after cloning).
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
mkdir -p "$R/third_party/src" && cd "$R/third_party/src"
for u in \
 https://download.qemu.org/qemu-10.2.1.tar.xz \
 https://download.gnome.org/sources/glib/2.86/glib-2.86.3.tar.xz \
 https://www.cairographics.org/releases/pixman-0.46.4.tar.gz \
 https://gitlab.freedesktop.org/slirp/libslirp/-/archive/v4.9.1/libslirp-v4.9.1.tar.gz \
 https://github.com/libusb/libusb/releases/download/v1.0.29/libusb-1.0.29.tar.bz2 \
 https://github.com/libffi/libffi/releases/download/v3.5.2/libffi-3.5.2.tar.gz \
 https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.46/pcre2-10.46.tar.bz2 ; do
  f=$(basename "$u"); [ -s "$f" ] || curl -sSfL -o "$f" "$u"; tar xf "$f"
done
[ -d "$R/qemu" ] || { cp -a qemu-10.2.1 "$R/qemu"; (cd "$R/qemu" && patch -p1 < "$R/patches/qemu-10.2.1-vmable.patch"); }
mkdir -p "$R/firmware/src"
[ -d "$R/firmware/src/edk2" ] || { cp -a qemu-10.2.1/roms/edk2 "$R/firmware/src/edk2"; (cd "$R/firmware/src/edk2" && patch -p1 < "$R/patches/edk2-vmable.patch"); }
echo "Sources ready. Next: scripts/build-deps.sh, scripts/build-qemu.sh, firmware/src/build-fw.sh"
