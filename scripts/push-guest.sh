#!/bin/bash
# Build and collect our files for the native Ubuntu (native/guest + compiled parts) and put them on the tablet.
#   scripts/push-guest.sh          -> native/build/guest + tablet
#   scripts/push-guest.sh build    -> native/build/guest + parts.tar, which the app puts beside a new Ubuntu
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=native/build/guest
mkdir -p $OUT/usr/local/lib/vmable
cp -a native/guest/. $OUT/
update-desktop-database $OUT/usr/local/lib/vmable/share/applications       # which files "Open in Android" is for
# the compositor's side of the virtual screen
scripts/gcc-arm64 -O2 -g -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-parameter -fPIC -fvisibility=hidden -shared \
    native/kms/vmable-kms.c native/kms/finger-fixes.c native/kms/finger-mouse.c native/kms/scroll-speed.c native/kms/title-drag.c native/kms/panel-rate.c -o $OUT/usr/local/lib/vmable/libvmable-kms.so -Wl,-soname,libvmable-kms.so -lm
# the speaker and the microphone
I=vm/native/sysroot/usr/include
scripts/gcc-arm64 -O2 -g -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-parameter -Wno-sign-compare -D_GNU_SOURCE -D_REENTRANT \
    -isystem $I/pipewire-0.3 -isystem $I/spa-0.2 native/sound/vmable-sound.c -o $OUT/usr/local/lib/vmable/vmable-sound -lpipewire-0.3 -lm
# the cameras
scripts/gcc-arm64 -O2 -g -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-parameter -Wno-sign-compare -D_GNU_SOURCE -D_REENTRANT \
    -isystem $I/pipewire-0.3 -isystem $I/spa-0.2 native/camera/vmable-camera.c -o $OUT/usr/local/lib/vmable/vmable-camera -lpipewire-0.3
# OBS's way to the device's video chip. The headers are those of Ubuntu's own OBS
O=vm/native/debs-obs; P=$OUT/usr/lib/aarch64-linux-gnu/obs-plugins
[ -d $O/x ] || (mkdir -p $O; export APT_CONFIG=$PWD/vm/native/apt/apt.conf; cd $O && apt-get download libobs-dev:arm64=32.2.2+ds-1build1 libsimde-dev && for d in *.deb; do dpkg-deb -x $d x; done)
mkdir -p $P
scripts/gcc-arm64 -O2 -g -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-parameter -Wno-sign-compare -D_GNU_SOURCE -fPIC -shared \
    -isystem $O/x/usr/include/obs -isystem $O/x/usr/include native/encoder/vmable-encoder.c -o $P/vmable-encoder.so
# GNOME's screen recorder's way to it
O=vm/native/debs-gst; P=$OUT/usr/lib/aarch64-linux-gnu/gstreamer-1.0; L=$O/x/usr/lib/aarch64-linux-gnu; I=vm/native/sysroot/usr
[ -d $O/x ] || (mkdir -p $O; export APT_CONFIG=$PWD/vm/native/apt/apt.conf; cd $O && apt-get download libgstreamer1.0-{dev,0}:arm64 libgstreamer-plugins-base1.0-{dev,0}:arm64 libglib2.0-0t64:arm64 && for d in *.deb; do dpkg-deb -x $d x; done)
mkdir -p $P
scripts/gcc-arm64 -O2 -g -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-parameter -Wno-sign-compare -D_GNU_SOURCE -fPIC -shared -fvisibility=hidden \
    -isystem $O/x/usr/include/gstreamer-1.0 -isystem $I/include/glib-2.0 -isystem $I/lib/aarch64-linux-gnu/glib-2.0/include \
    native/encoder/vmable-gst.c -o $P/libgstvmable.so $L/libgst{video,base,reamer}-1.0.so.0 $L/lib{gobject,glib}-2.0.so.0 -Wl,--unresolved-symbols=ignore-in-shared-libs
# VLC's way to it
O=vm/native/debs-vlc; P=$OUT/usr/lib/aarch64-linux-gnu/vlc/plugins/codec
[ -d $O/x ] || (mkdir -p $O; export APT_CONFIG=$PWD/vm/native/apt/apt.conf; cd $O && apt-get download libvlccore-dev:arm64 && for d in *.deb; do dpkg-deb -x $d x; done)
mkdir -p $P
scripts/gcc-arm64 -O2 -g -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-parameter -Wno-sign-compare -Wno-parentheses -D__PLUGIN__ -D_FILE_OFFSET_BITS=64 -D_REENTRANT -fPIC -shared \
    -isystem $O/x/usr/include/vlc/plugins native/decoder/vmable-vlc.c -o $P/libvmable_plugin.so
# the way of Chrome and most others: a VA-API driver
O=vm/native/debs-va
[ -d $O/x ] || (mkdir -p $O; export APT_CONFIG=$PWD/vm/native/apt/apt.conf; cd $O && apt-get download libva-dev:arm64 && for d in *.deb; do dpkg-deb -x $d x; done)
mkdir -p $OUT/usr/local/lib/vmable/dri
scripts/gcc-arm64 -O2 -g -Wall -Wextra -Wno-missing-field-initializers -Wno-unused-parameter -Wno-sign-compare -Wno-missing-braces -fPIC -shared -fvisibility=hidden \
    -isystem $O/x/usr/include native/decoder/vmable-va.c -o $OUT/usr/local/lib/vmable/dri/vmable_drv_video.so
# avahi-daemon among users who are all the same one
scripts/gcc-arm64 -O2 -Wall -Wextra -D_GNU_SOURCE -fPIC -shared native/print/avahi-fixes.c -o $OUT/usr/local/lib/vmable/avahi-fixes.so
# stops the largest program before Android stops them all
scripts/gcc-arm64 -O2 -Wall -Wextra -Wno-missing-field-initializers -D_GNU_SOURCE -static -s native/memory/vmable-memory.c -o $OUT/usr/local/lib/vmable/vmable-memory
# bubblewrap's place taken: the phone's kernel has no namespaces, vmrun shows the sandbox its files instead
scripts/gcc-arm64 -O2 -Wall -Wextra -Wno-missing-field-initializers -D_GNU_SOURCE -static -s native/box/bwrap.c -o $OUT/usr/local/bin/bwrap
# FUSE's: how Flatpak's programs get the files that the user chooses
scripts/build-documents.sh $OUT/usr/local/lib/vmable/vmable-documents
# The one package of Ubuntu's that its desktop image lacks: the image has dbus-broker, which only works under systemd.
# From Ubuntu's signed archive, in the image's version; vmable-setup installs it.
DEB=vm/native/debs-guest/dbus-daemon_1.16.2-5ubuntu2_arm64.deb
[ -f $DEB ] || (mkdir -p ${DEB%/*}; export APT_CONFIG=$PWD/vm/native/apt/apt.conf; cd ${DEB%/*} && apt-get download dbus-daemon:arm64=1.16.2-5ubuntu2)
cp $DEB $OUT/usr/local/lib/vmable/
if [ "${1:-}" = build ]; then
    A=android/app/src/main/assets/native; mkdir -p $A
    scripts/native-parts.py vm/native/mesa-inst $OUT > $A/parts.tar
    ls -l $A
    exit
fi
tar -C $OUT -cf - --owner=0 --group=0 . | scripts/nsh.py -i 'umask 022; cd u && tar -xf -'
