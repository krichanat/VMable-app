#!/bin/bash
# The document portal, which lets sandboxed programs (Flatpak) use the files that the user chooses, without FUSE. It is the original of the
# version that Ubuntu has, with native/documents/document-portal-links.c in the place of its file system.
#   scripts/build-documents.sh OUTPUT
set -euo pipefail
cd "$(dirname "$0")/.."
V=1.21.1 SUM=bbd59d7deb8b8c025cda2ecfad970f32a1edf48e13909f87b6be6f24533bee32
SRC=third_party/src/xdg-desktop-portal-$V OUT=$1 ROOT=$PWD
LIB=vm/native/rootfs/usr/lib/aarch64-linux-gnu INC=vm/native/sysroot/usr/include

if [ ! -d $SRC ]; then
    T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
    curl -sfL -o "$T/x.tar.xz" https://github.com/flatpak/xdg-desktop-portal/releases/download/$V/xdg-desktop-portal-$V.tar.xz
    echo "$SUM  $T/x.tar.xz" | sha256sum -c --quiet
    mkdir "$T/x"; tar -C "$T/x" -xf "$T/x.tar.xz" --no-same-owner; mv "$T/x/xdg-desktop-portal-$V" $SRC
fi
# the headers, from Ubuntu's signed archive
for p in libgio-2.0-dev:gio-unix-2.0 libjson-glib-dev:json-glib-1.0; do
    [ -d $INC/${p#*:} ] && continue
    D=vm/native/debs-arm64; mkdir -p $D
    (export APT_CONFIG=$ROOT/vm/native/apt/apt.conf; cd $D; ls ${p%:*}_*.deb >/dev/null 2>&1 || apt-get -q download ${p%:*}:arm64)
    dpkg-deb -x "$(ls $D/${p%:*}_*.deb | tail -1)" vm/native/sysroot
done

B=vm/native/documents-build; mkdir -p $B
cat >$B/config.h <<X
#define _GNU_SOURCE 1
#define G_LOG_DOMAIN "xdg-desktop-portal"
#define GETTEXT_PACKAGE "xdg-desktop-portal"
#define PACKAGE_STRING "xdg-desktop-portal $V, VMable"
#define DATADIR "/usr/share"
#define LIBEXECDIR "/usr/libexec"
#define LOCALEDIR "/usr/share/locale"
#define SYSCONFDIR "/etc"
#define HAVE_RENAMEAT2 1
#define HAVE_SPLICE 1
#define HAVE_PIDFD_OPEN 1
#define HAVE_SYS_VFS_H 1
#define HAVE_SYS_MOUNT_H 1
#define HAVE_SYS_STATFS_H 1
#define HAVE_SYS_XATTR_H 1
#define HAVE_SYS_EXTATTR_H 0
#define HAVE_GEOCLUE 0
#define HAVE_LIBSYSTEMD 0
#define HAVE_GUDEV 0
X
printf '#define HAVE_%s 1\n' DECL_RENAMEAT2 DECL_MEMFD_CREATE DECL_COPY_FILE_RANGE CLOSE_RANGE >$B/libglnx-config.h
code() { (cd $B && gdbus-codegen --generate-c-code $1 --interface-prefix "$2" --c-namespace "$3" "${@:4}"); }
code permission-store-dbus org.freedesktop.impl.portal Xdg "$ROOT"/$SRC/data/org.freedesktop.impl.portal.PermissionStore.xml
code document-portal-dbus org.freedesktop.portal XdpDbus "$ROOT"/$SRC/data/org.freedesktop.portal.{Documents,FileTransfer}.xml
glib-mkenums --template=<(cat <<'X'
/*** BEGIN file-header ***/
#pragma once
#include <glib-object.h>
/*** END file-header ***/
/*** BEGIN value-header ***/
GType @enum_name@_get_type (void);
#define @ENUMPREFIX@_TYPE_@ENUMSHORT@ (@enum_name@_get_type ())
/*** END value-header ***/
X
) $SRC/src/xdp-app-info-private.h >$B/xdp-enum-types.h
glib-mkenums --template=<(cat <<'X'
/*** BEGIN file-header ***/
#include "config.h"
#include "xdp-app-info-private.h"
#include "xdp-enum-types.h"
/*** END file-header ***/
/*** BEGIN value-header ***/
GType @enum_name@_get_type (void)
{
  static gsize type;
  if (g_once_init_enter (&type)) {
    static const G@Type@Value values[] = {
/*** END value-header ***/
/*** BEGIN value-production ***/
      { @VALUENAME@, "@VALUENAME@", "@valuenick@" },
/*** END value-production ***/
/*** BEGIN value-tail ***/
      { 0, NULL, NULL }
    };
    g_once_init_leave (&type, g_@type@_register_static (g_intern_static_string ("@EnumName@"), values));
  }
  return type;
}
/*** END value-tail ***/
X
) $SRC/src/xdp-app-info-private.h >$B/xdp-enum-types.c
# Which files are on its own file system it knows by their device. Here none are, though that is the device of all files.
sed 's/^  fuse_dev = stbuf.st_dev;$/  fuse_dev = (dev_t) -1;/' $SRC/document-portal/document-portal.c >$B/document-portal.c
cmp -s $SRC/document-portal/document-portal.c $B/document-portal.c && { echo "document-portal.c is not as it was" >&2; exit 1; }

mkdir -p "$(dirname "$OUT")"
scripts/gcc-arm64 -O2 -s -w -D_GNU_SOURCE -DGLIB_VERSION_MIN_REQUIRED=GLIB_VERSION_2_72 -I$B -I$SRC -I$SRC/src -I$SRC/document-portal -I$SRC/document-portal/gvdb -I$SRC/subprojects/libglnx \
    -isystem $INC/glib-2.0 -isystem vm/native/sysroot/usr/lib/aarch64-linux-gnu/glib-2.0/include -isystem $INC/gio-unix-2.0 -isystem $INC/json-glib-1.0 \
    $B/*.c native/documents/document-portal-links.c $SRC/document-portal/{file-transfer,document-store,permission-db,gvdb/gvdb-reader,gvdb/gvdb-builder}.c \
    $SRC/src/xdp-{app-info,app-info-flatpak,app-info-host,app-info-registry,app-info-snap,app-info-linyaps,sealed-fd,usb-query,utils}.c $SRC/src/sd-escape.c \
    $(ls $SRC/subprojects/libglnx/*.c | grep -v testutils) \
    -o "$OUT" $LIB/libgio-2.0.so.0 $LIB/libgobject-2.0.so.0 $LIB/libglib-2.0.so.0 $LIB/libjson-glib-1.0.so.0
