#!/usr/bin/env bash
# PC-assisted Ubuntu Desktop ARM64 install for VMable: boots the official ISO's kernel in the host
# QEMU with an autoinstall seed (guest/linux/user-data, NoCloud "CIDATA" drive) and powers off when
# the install is done. Result: vm/ubuntu/disk.qcow2 + vars.fd, ready for deploy-vm-to-tablet.sh.
# Usage: scripts/prepare-ubuntu.sh [ubuntu-XX.YY-desktop-arm64.iso] [disk GB]
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
ISO=$(realpath "${1:-$R/dl/ubuntu/ubuntu-26.10-desktop-arm64.iso}")
GB=${2:-32}
U=$R/vm/ubuntu; mkdir -p "$U"; cd "$U"
QEMU=${QEMU:-$R/third_party/build-host/qemu/qemu-system-aarch64}

# kernel + initrd straight from the ISO (fw_cfg direct boot lets us add "autoinstall")
7z e -y -o"$U/boot" "$ISO" casper/vmlinuz casper/initrd >/dev/null
rm -rf seed; mkdir -p seed; cp "$R/guest/linux/user-data" "$R/guest/linux/meta-data" seed/
genisoimage -quiet -V CIDATA -J -r -o seed.iso seed      # NoCloud seed (volume label cidata)
[ -f disk.qcow2 ] || qemu-img create -q -f qcow2 -o cluster_size=65536,lazy_refcounts=on disk.qcow2 ${GB}G
cp "$R/firmware/vmable-vars.fd" vars.fd          # no Secure Boot keys (direct kernel boot)

echo "== installing (watch: scripts/vncview.py 127.0.0.1 5908; log: vm/ubuntu/serial.log)"
"$QEMU" -name vmable-ubuntu-install -M virt,highmem=on,gic-version=3,virtualization=off \
  -accel tcg,thread=multi,tb-size=1024 -cpu cortex-a76 -smp 8 -m 6G \
  -drive if=pflash,format=raw,readonly=on,file=$R/firmware/vmable-code.fd \
  -drive if=pflash,format=raw,file=$U/vars.fd \
  -kernel boot/vmlinuz -initrd boot/initrd -append "autoinstall console=ttyAMA0 console=tty0 ---" \
  -device virtio-gpu-pci,xres=1280,yres=800 \
  -device qemu-xhci,id=xhci -device usb-kbd,bus=xhci.0 -device usb-tablet,bus=xhci.0 \
  -drive file=$U/disk.qcow2,if=none,id=sys,cache=unsafe,discard=unmap,aio=threads -device nvme,drive=sys,serial=VMABLE0001 \
  -drive file=$ISO,if=none,id=cd,media=cdrom,readonly=on -device usb-storage,drive=cd,bus=xhci.0,removable=on \
  -drive file=$U/seed.iso,if=none,id=seed,media=cdrom,readonly=on \
  -device usb-storage,drive=seed,bus=xhci.0,removable=on \
  -device virtio-rng-pci -nic none \
  -display none -vnc 127.0.0.1:8 -serial file:$U/serial.log \
  -qmp unix:$U/qmp.sock,server=on,wait=off
echo "== install finished (VM powered off)"
qemu-img check -q disk.qcow2 && echo "disk ok: $(du -h disk.qcow2 | cut -f1)"
