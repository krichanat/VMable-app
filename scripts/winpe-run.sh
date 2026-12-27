#!/usr/bin/env bash
# Boot Microsoft's WinPE (boot.wim from the install media) in the host QEMU against a VM disk and
# run guest/winpe-prepare.cmd, which does whatever the "vmable" folder on the WinPE disc asks for:
#   unattend.xml present  -> bcdboot + offline unattend + VMable agent  (fresh image from install.wim)
#   winpe-tune.cmd present -> VMable offline tuning (apps, services, registry, BCD)  (any image)
# Usage: scripts/winpe-run.sh <disk.qcow2> [prepare|tune|both]
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
DISK=$(realpath "$1"); MODE=${2:-both}
W=$R/vm/winpe; mkdir -p "$W"; cd "$W"
QEMU=${QEMU:-$R/third_party/build-host/qemu/qemu-system-aarch64}
M=$R/dl/media
crlf(){ sed 's/\r*$/\r/' "$1" > "$2"; }

rm -rf pe; mkdir -p pe/sources pe/vmable
cp -r "$M/boot" "$M/efi" "$M/bootmgr.efi" pe/
if [ ! -f boot.wim ] || [ "$R/guest/winpe-prepare.cmd" -nt boot.wim ]; then
  cp "$M/sources/boot.wim" boot.wim
  crlf "$R/guest/winpe-prepare.cmd" vmable-prepare.cmd
  printf '[LaunchApps]\r\n%%SYSTEMROOT%%\\System32\\cmd.exe, /c %%SYSTEMROOT%%\\System32\\vmable-prepare.cmd\r\n' > winpeshl.ini
  # Boot index 2 (Setup image): winpeshl.ini replaces setup.exe with our script.
  wimlib-imagex update boot.wim 2 --rebuild <<EOF
add winpeshl.ini /Windows/System32/winpeshl.ini
add vmable-prepare.cmd /Windows/System32/vmable-prepare.cmd
EOF
fi
ln boot.wim pe/sources/boot.wim 2>/dev/null || cp boot.wim pe/sources/boot.wim
if [ "$MODE" != tune ]; then
  cp "$R/guest/unattend-offline.xml" pe/vmable/unattend.xml
  crlf "$R/guest/firstlogon.cmd" pe/vmable/firstlogon.cmd
  cp "$R/guest/vmable-agent.ps1" pe/vmable/
fi
if [ "$MODE" != prepare ]; then
  crlf "$R/guest/winpe-tune.cmd" pe/vmable/winpe-tune.cmd
  crlf "$R/guest/setupcomplete.cmd" pe/vmable/setupcomplete.cmd
fi
rm -f winpe.iso
genisoimage -quiet -udf -iso-level 3 -J -l -D -N -relaxed-filenames -allow-limited-size \
  -V VMABLE_PE -e efi/microsoft/boot/efisys_noprompt.bin -no-emul-boot -o winpe.iso pe
rm -rf pe pe-tpm; cp "$R/firmware/vmable-vars-ms.fd" pe-vars.fd; mkdir -p pe-tpm
echo "== WinPE ($MODE) on $DISK  (watch: scripts/vncview.py 127.0.0.1 5906)"
timeout 3600 "$QEMU" -name vmable-winpe -M virt,highmem=on,gic-version=3,virtualization=off \
  -accel tcg,thread=multi,tb-size=512 -cpu cortex-a76 -smp 6 -m 3G \
  -drive if=pflash,format=raw,readonly=on,file=$R/firmware/vmable-code.fd \
  -drive if=pflash,format=raw,file=$W/pe-vars.fd \
  -tpmdev libtpms,id=tpm0,path=$W/pe-tpm -device tpm-tis-device,tpmdev=tpm0 \
  -device ramfb -fw_cfg name=opt/vmable/resolution,string=1024x768 \
  -device qemu-xhci,id=xhci -device usb-kbd,bus=xhci.0 \
  -drive file=$DISK,if=none,id=sys,cache=unsafe,aio=threads -device nvme,drive=sys,serial=VMABLE0001 \
  -drive file=$W/winpe.iso,if=none,id=cd,media=cdrom,readonly=on -device usb-storage,drive=cd,bus=xhci.0,removable=on \
  -nic none -display none -vnc 127.0.0.1:6 -serial null -no-reboot \
  -qmp unix:$W/pe-qmp.sock,server=on,wait=off
rm -rf pe-vars.fd pe-tpm
echo "== WinPE finished"
