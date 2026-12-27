#!/bin/bash
# vmrun's drives (native/tests/drive-test.c) on the tablet, with the vmrun that was built last and a drive that only this test has.
# It leaves nothing behind, and an Ubuntu that is running does not notice.
# drive-test.sh usb: instead, files on the drive "Android" in the Ubuntu that runs, with the vmrun that is installed. USB drives are
# below /storage as well, and behave the same.
cd "$(dirname "$0")/../.." || exit
if [ "$1" = usb ]; then
    I=/storage/emulated/0/Download/vt-vmable
    trap 'scripts/nsh.py "rm -rf '$I' u/tmp/vt-s u/tmp/vt-m"' EXIT
    scripts/nsh.py 'mkdir '$I
    scripts/dev/in.sh 40 'cd /media/ubuntu/Android/Download/vt-vmable && [ "$(pwd -P)" = "$PWD" ] || exit; mkdir -p /tmp/vt-s/a/b; echo 1 >/tmp/vt-s/a/x; echo 2 >"/tmp/vt-s/a/b/ก y"
t() { "$@" >/dev/null && echo "ok   usb: $*" || echo "BAD  usb: $*"; }
t cp -r /tmp/vt-s/a r; t cp -a /tmp/vt-s/a a; t gnucp -a /tmp/vt-s/a g; t diff -r /tmp/vt-s/a a; t diff -r /tmp/vt-s/a g; t mv a b; t chmod 700 b; t chown $(id -u) b
t tar -czf a.tgz b; mkdir o; t tar -xzf a.tgz -C o; t diff -r b o/b; t mv b /tmp/vt-m; t mv /tmp/vt-m b; t rm -r b g'
    exit
fi
BIN=$(ls -d "$("$(dirname "$(readlink -f "$0")")/../sdk")"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64/bin | sort -V | tail -1)
T=$(mktemp -d "${VMABLE_TMP:-/tmp}/drive.XXXX"); trap 'rm -r "$T"' EXIT
"$BIN/clang" --target=aarch64-linux-android33 -static -O1 -Wall native/tests/drive-test.c -o "$T/drive-test" && cp native/build/vmrun "$T/" || exit
cat >"$T/go.sh" <<'S'
cd /data/data/com.vmable.dev/files || exit
U=$PWD/u; trap 'rm -rf vt-drive disks/vt disks/vt.space u/media/ubuntu/vt u/.vmable/drives/vt u/dev/sdz u/tmp/vt-*' EXIT
[ -e u/.vmable/full ] && echo "a disk of the user is full: not now" && exit 1
mkdir -p disks/vt u/media/ubuntu u/.vmable/drives
fallocate -l 41943040 disks/vt.space && truncate -s 67108864 disks/vt.space
ln -s "$U/.//../disks/vt" u/media/ubuntu/vt; ln -s /media/ubuntu/vt u/.vmable/drives/vt
cp vt-drive/drive-test u/tmp/vt-test
v() { vt-drive/vmrun --root $U --cwd / /usr/bin/env PATH=/usr/bin:/bin "$@"; }
v python3 -c 'import socket; socket.socket(socket.AF_UNIX).bind("/dev/sdz")'
v /tmp/vt-test
v bash -c 'cd /media/ubuntu/vt && cp /usr/bin/true . && ./true && echo "ok   programs run from it"; cd dir && pwd -P; df -h . | tail -1; find /media/ubuntu/vt | sort | tr "\n" " "; echo; ls -l /media/ubuntu | tail -1; rm -r /media/ubuntu/vt/dir/deep && echo "ok   rm -r"; tar -cf - -C /media/ubuntu vt | tar -t | wc -l'
truncate -s 0 disks/vt.space; truncate -s 67108864 disks/vt.space; echo >u/.vmable/full
v /tmp/vt-test full; rm u/.vmable/full
S
# As run-as: an app itself may not start programs from its files.
ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
tar -C "$T" -cf "$T/all.tar" vmrun drive-test go.sh && "$ADB" push "$T/all.tar" /data/local/tmp/vt-drive.tar >/dev/null 2>&1 &&
    "$ADB" shell 'chmod 644 /data/local/tmp/vt-drive.tar; run-as com.vmable.dev sh -c "cd files && mkdir -p vt-drive && tar -xf /data/local/tmp/vt-drive.tar -C vt-drive && sh vt-drive/go.sh" 2>&1; rm -f /data/local/tmp/vt-drive.tar'
