#!/usr/bin/env python3
"""
Fix the prepared Ubuntu image (vm/ubuntu/disk.qcow2) in place, before it goes to the tablet:
  1. /etc/dconf/db/local.d/00-vmable was written with literal "\\n" by the autoinstall seed, so
     dconf ignored it and none of the VMable desktop settings applied (animations, screen lock,
     file indexing, background updates). Rewrite it with real newlines and run `dconf update`.
  2. GDM autologin was missing (custom.conf back to the package default): boot straight to the
     desktop as `user`.
  3. Install the VMable clipboard extension from the VMABLETOOLS drive (same files the app ships).
  4. Speed: an emulated CPU (TCG, no KVM on the tablet) has no headroom for the background work a
     desktop install does. Turn off what a VM does not need (snapd, PackageKit, apt/fwupd timers,
     file indexing, update notifier), skip the first-login wizard, keep GNOME animations off.
     Undo snapd: sudo systemctl unmask snapd.service snapd.socket snapd.seeded.service && sudo systemctl enable --now snapd
An internal snapshot "before-fixes" is taken first, so `qemu-img snapshot -a before-fixes` undoes it.
Usage: python3 -I scripts/ubuntu-apply-fixes.py [--no-window] [--disk D.qcow2 --vars VARS.fd]
  (--disk/--vars: fix another image, e.g. one pulled from the tablet)
"""
import base64, importlib.util, os, shutil, subprocess, sys, time

here = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("pct", f"{here}/pc-test-guest.py")
t = importlib.util.module_from_spec(spec); spec.loader.exec_module(t)
R, W = t.R, t.W
TOOLS = f"{R}/android/app/src/main/assets/guest/linux"

FIX = r"""
set -e
f=/etc/dconf/db/local.d/00-vmable
if [ -f $f ] && grep -q '\\n' $f; then sed -i 's/\\n/\n/g' $f; echo "fixed $f"; fi
cat > /etc/gdm3/custom.conf <<'EOF'
# GDM configuration storage (VMable: boot straight to the desktop)
[daemon]
AutomaticLoginEnable=true
AutomaticLogin=user

[security]

[debug]
EOF
echo "autologin on"
dev=$(lsblk -rno PATH,LABEL | awk '$2=="VMABLETOOLS"{print $1}' | head -1)
mkdir -p /mnt/vt && mount -o ro "$dev" /mnt/vt
(cd /tmp && sh /mnt/vt/install.sh)
umount /mnt/vt
dconf update && echo "dconf ok"
# /boot/efi is not needed to boot. On the tablet the VM is slow enough that udev can miss
# systemd's 90 s device timeout for the ESP, which used to drop Ubuntu into emergency mode.
if grep -qE '^[^#].*[[:space:]]/boot/efi[[:space:]]' /etc/fstab && ! grep -qE '/boot/efi.*nofail' /etc/fstab; then
  sed -i -E '/[[:space:]]\/boot\/efi[[:space:]]/ s/(vfat[[:space:]]+)([^[:space:]]+)/\1\2,nofail,x-systemd.device-timeout=10min/' /etc/fstab
fi
grep /boot/efi /etc/fstab
# Boot report on the serial console (the app keeps it in run/serial.log): where boot time goes.
cat > /etc/systemd/system/vmable-boot-report.service <<'EOF2'
[Unit]
Description=VMable boot report on the serial console
After=graphical.target
[Service]
Type=oneshot
ExecStart=/bin/sh -c 'sleep 20; { echo "=== VMABLE BOOT REPORT"; systemd-analyze; systemd-analyze blame | head -25; systemd-analyze critical-chain graphical.target; systemctl --failed --no-legend; loginctl list-sessions --no-legend; nproc; free -m; echo "=== END"; } > /dev/ttyAMA0 2>&1'
[Install]
WantedBy=graphical.target
EOF2
systemctl enable vmable-boot-report.service
# GNOME Shell under TCG on a tablet needs more than systemd's default 90 s to come up; at the
# timeout systemd SIGKILLs it and the whole session falls back to the console.
for u in org.gnome.Shell@.service gnome-session-manager@.service; do
  mkdir -p /etc/systemd/user/$u.d
  printf '[Service]\nTimeoutStartSec=15min\n' > /etc/systemd/user/$u.d/50-vmable-slow-vm.conf
done
mkdir -p /etc/systemd/system/gdm.service.d
printf '[Service]\nTimeoutStartSec=15min\n' > /etc/systemd/system/gdm.service.d/50-vmable-slow-vm.conf
# Services with no use in a VM that cost boot time on an emulated CPU
systemctl disable ModemManager.service cups-browsed.service kdump-tools.service whoopsie.service \
  apport.service NetworkManager-wait-online.service 2>/dev/null || true
ls /etc/systemd/user/*.d/50-vmable-slow-vm.conf
# ---- Speed (4) ----
# snapd seeding/refresh runs at every boot and decompresses squashfs images: minutes of CPU under TCG
systemctl mask snapd.service snapd.socket snapd.seeded.service snapd.apparmor.service 2>/dev/null || true
# package/firmware/maintenance timers and daemons
systemctl mask packagekit.service unattended-upgrades.service fwupd.service fwupd-refresh.timer \
  apt-daily.timer apt-daily-upgrade.timer man-db.timer motd-news.timer plocate-updatedb.timer \
  e2scrub_all.timer ua-timer.timer esm-cache.service upki-fetch.service upki-fetch.timer \
  systemd-networkd-wait-online.service 2>/dev/null || true
# per-user: file indexer (tracker 3 / localsearch) and update notifier
systemctl --global mask tracker-miner-fs-3.service localsearch-3.service tracker-extract-3.service \
  localsearch-extractor-3.service 2>/dev/null || true
for d in update-notifier gnome-software-service org.gnome.Software tracker-miner-fs-3 localsearch-3; do
  f=/etc/xdg/autostart/$d.desktop
  if [ -f $f ] && ! grep -q '^Hidden=true' $f; then sed -i '/^\[Desktop Entry\]/a Hidden=true' $f; echo "autostart off: $d"; fi
done
# first-login wizard (gnome-initial-setup): done for the existing user and for new ones. Ubuntu starts
# it from systemd user units; the upgrade-login one ("what's new") ignores the done file, so mask both.
systemctl --global mask gnome-initial-setup-first-login.service gnome-initial-setup-upgrade-login.service 2>/dev/null || true
for h in /home/user /etc/skel; do
  mkdir -p $h/.config && echo yes > $h/.config/gnome-initial-setup-done
done
chown -R user:user /home/user/.config 2>/dev/null || true
echo "speed fixes on"
sync
"""


def main():
    if "--disk" in sys.argv:
        t.DISK = sys.argv[sys.argv.index("--disk") + 1]
    if "--vars" in sys.argv:
        t.VARS = sys.argv[sys.argv.index("--vars") + 1]
    snaps = subprocess.run(["qemu-img", "snapshot", "-l", t.DISK], capture_output=True, text=True).stdout
    if "before-fixes" not in snaps:   # keep the very first pre-fix state on re-runs
        subprocess.run(["qemu-img", "snapshot", "-c", "before-fixes", t.DISK], check=True)
    args = [t.QEMU, "-name", "vmable-ubuntu-fixes",
            "-M", "virt,highmem=on,gic-version=3,virtualization=off",
            "-accel", "tcg,thread=multi,tb-size=512", "-cpu", "cortex-a76", "-smp", "6", "-m", "3072",
            "-drive", f"if=pflash,format=raw,readonly=on,file={R}/firmware/vmable-code.fd",
            "-drive", f"if=pflash,format=raw,file={t.VARS}",
            "-device", "virtio-gpu-pci,xres=1280,yres=800",
            "-display", "none", "-vnc", "127.0.0.1:9", "-L", f"{R}/qemu/pc-bios",
            "-device", "qemu-xhci,id=xhci", "-device", "usb-kbd,bus=xhci.0", "-device", "usb-tablet,bus=xhci.0",
            "-drive", f"file={t.DISK},if=none,id=sys,format=qcow2,cache=writeback,aio=threads",
            "-device", "nvme,drive=sys,serial=VMABLE0001",
            "-drive", f"if=none,id=tools,format=raw,readonly=on,file.driver=vvfat,file.dir={TOOLS},file.label=VMABLETOOLS",
            "-device", "usb-storage,drive=tools,bus=xhci.0,removable=on",
            "-device", "virtio-rng-pci", "-nic", "none",
            "-serial", f"unix:{W}/serial.sock,server=on,wait=off", "-no-user-config", "-nodefaults"]
    qemu = subprocess.Popen(args, stdout=open(f"{W}/qemu.log", "w"), stderr=subprocess.STDOUT)
    viewer = None
    if "--no-window" not in sys.argv and shutil.which("remmina"):
        time.sleep(1.5)
        viewer = subprocess.Popen(["remmina", "-c", "vnc://127.0.0.1:5909"],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    ok = False
    try:
        for _ in range(100):
            if os.path.exists(f"{W}/serial.sock"):
                break
            time.sleep(0.1)
        con = t.Console(f"{W}/serial.sock")
        con.read_until(r"login: ?$", 900)
        con.write(t.USER + "\n"); con.read_until(r"Password: ?$", 30)
        con.write(t.PASSWORD + "\n"); con.read_until(r"\$ ?$", 60)
        con.write("export PS1='$ ' TERM=dumb; stty -echo cols 200\n"); time.sleep(1)
        with con.cv:
            con.buf = ""
        b64 = base64.b64encode(FIX.encode()).decode()
        out = con.run(f"echo {b64} | base64 -d > /tmp/fix.sh && echo {t.PASSWORD} | sudo -S -p '' sh /tmp/fix.sh 2>&1; echo rc=$?", 300)
        print(out)
        ok = out.strip().endswith("rc=0")
        con.write(f"echo {t.PASSWORD} | sudo -S -p '' poweroff\n")
        qemu.wait(300)
    finally:
        if qemu.poll() is None:
            qemu.kill(); qemu.wait()
        if viewer:
            viewer.terminate()
        shutil.rmtree(W, ignore_errors=True)
    print("image fixed" if ok else "FIX FAILED")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
