#!/usr/bin/env bash
# Install Windows 11 Pro ARM64 into vm/win11.qcow2 on the PC (TCG), same machine model as the tablet.
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
cd $R/vm
[ -f win11.qcow2 ] || qemu-img create -f qcow2 -o cluster_size=64k,lazy_refcounts=on win11.qcow2 64G
[ -f vars.fd ] || cp $R/firmware/vmable-vars-ms.fd vars.fd   # Microsoft Secure Boot keys enrolled
exec $R/third_party/build-host/qemu/qemu-system-aarch64 \
  -name vmable-install -M virt,highmem=on,gic-version=3,virtualization=off \
  -accel tcg,thread=multi,tb-size=1024 -cpu cortex-a76 -smp 8 -m 6G \
  -drive if=pflash,format=raw,readonly=on,file=$R/firmware/vmable-code.fd \
  -drive if=pflash,format=raw,file=vars.fd \
  -tpmdev libtpms,id=tpm0,path=$R/vm/tpm -device tpm-tis-device,tpmdev=tpm0 \
  -device ramfb -fw_cfg name=opt/vmable/resolution,string=1496x1060 \
  -device qemu-xhci,id=xhci,p2=8,p3=8 -device usb-kbd,bus=xhci.0 -device usb-tablet,bus=xhci.0 \
  -device usb-mouse,bus=xhci.0 -device usb-vmable-touch,bus=xhci.0 \
  -drive file=win11.qcow2,if=none,id=sys,cache=unsafe,discard=unmap,aio=threads \
  -device nvme,drive=sys,serial=VMABLE0001 \
  -drive file=$R/images/Win11_24H2_Pro_ARM64_en-us_unattend.iso,if=none,id=cd,media=cdrom,readonly=on \
  -device usb-storage,drive=cd,bus=xhci.0,removable=on \
  -nic none -rtc base=localtime \
  -display none -vnc 127.0.0.1:5 \
  -qmp unix:$R/vm/qmp.sock,server=on,wait=off \
  -serial file:$R/vm/serial.log
