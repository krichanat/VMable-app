#!/usr/bin/env bash
# PC-assisted Windows install (Renegade-style): build vm/win11.qcow2 directly from install.wim/esd
# instead of running Windows Setup inside the (slow, TCG) VM.
#
#   1. GPT layout:  ESP 260 MiB (FAT32) | MSR 16 MiB | Windows (NTFS) | 1 MiB backup GPT
#   2. mkntfs on a sparse partition image, `wimlib-imagex apply` (libntfs-3g, no root/mount)
#   3. concatenate head+ESP+MSR+NTFS+tail into a qcow2 (qemu-img converts several inputs as one)
#   4. boot WinPE once in the host QEMU: bcdboot (boot files + BCD on the ESP) and copy the
#      offline unattend.xml + VMable agent into the image, then power off
#   5. first boot (specialize + OOBE, local account) happens on the tablet or with host-install.sh
#
# No root needed. Peak disk use ~2x the applied image (~13 GB each).
# Usage: scripts/prepare-disk-from-wim.sh [image.esd|wim] [index]
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
WIM=${1:-$R/dl/win11_arm64_en-us.esd}
IDX=${2:-6}                       # 6 = Windows 11 Pro in the en-us ARM64 ESD
SIZE_GB=${SIZE_GB:-64}
W=$R/vm/wimbuild
QEMU=${QEMU:-$R/third_party/build-host/qemu/qemu-system-aarch64}
mkdir -p "$W"; cd "$W"

wimlib-imagex info "$WIM" "$IDX" | grep -E "^(Name|Architecture|Build):"
[ "$(wimlib-imagex info "$WIM" "$IDX" | awk '/^Architecture:/{print $2}')" = ARM64 ] || { echo "image $IDX is not ARM64"; exit 1; }

MiB=1048576
DISK=$(( SIZE_GB * 1024 * MiB ))
ESP_OFF=$MiB;                  ESP_SZ=$(( 260 * MiB ))
MSR_OFF=$(( ESP_OFF + ESP_SZ )); MSR_SZ=$(( 16 * MiB ))
WIN_OFF=$(( MSR_OFF + MSR_SZ )); WIN_SZ=$(( DISK - WIN_OFF - MiB ))
s(){ echo $(( $1 / 512 )); }

if [ ! -f .gpt.done ]; then
  echo "== partition table"
  rm -f gpt.img; truncate -s $DISK gpt.img
  sgdisk -Z -o \
    -n 1:$(s $ESP_OFF):$(( $(s $MSR_OFF) - 1 )) -t 1:ef00 -c 1:"EFI system partition" \
    -n 2:$(s $MSR_OFF):$(( $(s $WIN_OFF) - 1 )) -t 2:0c01 -c 2:"Microsoft reserved partition" \
    -n 3:$(s $WIN_OFF):$(( $(s $WIN_OFF) + $(s $WIN_SZ) - 1 )) -t 3:0700 -c 3:"Basic data partition" \
    gpt.img
  dd if=gpt.img of=head.img bs=$MiB count=1 status=none
  dd if=gpt.img of=tail.img bs=$MiB skip=$(( DISK / MiB - 1 )) count=1 status=none
  rm -f gpt.img
  rm -f esp.img msr.img; truncate -s $ESP_SZ esp.img; truncate -s $MSR_SZ msr.img
  mkfs.vfat -F 32 -S 512 -n SYSTEM -h $(s $ESP_OFF) esp.img >/dev/null
  touch .gpt.done
fi

if [ ! -f .apply.done ]; then
  echo "== NTFS + apply $WIM:$IDX (takes a while)"
  rm -f win.img; truncate -s $WIN_SZ win.img
  mkntfs -F -Q -q -L Windows -s 512 -c 4096 -p $(s $WIN_OFF) -H 255 -S 63 win.img
  wimlib-imagex apply "$WIM" "$IDX" win.img
  touch .apply.done
fi

if [ ! -f .qcow2.done ]; then
  echo "== assemble qcow2"
  rm -f "$R/vm/win11.qcow2"
  qemu-img convert -p -f raw -O qcow2 -o cluster_size=65536,lazy_refcounts=on \
    head.img esp.img msr.img win.img tail.img "$R/vm/win11.qcow2"
  [ "$(qemu-img info --output=json "$R/vm/win11.qcow2" | python3 -c 'import json,sys;print(json.load(sys.stdin)["virtual-size"])')" = $DISK ]
  rm -f win.img
  touch .qcow2.done
fi

if [ ! -f .winpe.done ]; then
  "$R/scripts/winpe-run.sh" "$R/vm/win11.qcow2" ${WINPE_MODE:-both}
  touch .winpe.done
fi

# Verify: bcdboot wrote BCD + bootmgfw.efi into the ESP (FAT short names in the directory entries).
rm -f check-esp.img
qemu-img dd -f qcow2 -O raw if="$R/vm/win11.qcow2" of=check-esp.img bs=$MiB skip=1 count=261
if grep -qa "BCD        " check-esp.img && grep -qa "BOOTAA64EFI" check-esp.img; then
  echo "ESP: BCD + EFI/Boot/bootaa64.efi present"; rm -f check-esp.img
else
  echo "ESP: boot files NOT found (see C:\\vmable-bcdboot.log; VNC :6 while WinPE runs)"; rm -f check-esp.img; exit 1
fi
echo "== done: $R/vm/win11.qcow2 (run deploy-vm-to-tablet.sh or host-install.sh for first boot)"
