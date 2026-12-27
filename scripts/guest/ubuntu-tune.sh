#!/bin/bash
# Make Ubuntu GNOME lighter for running under TCG (no KVM on Android): every instruction the guest
# runs is translated, so work the guest does not need is the cheapest thing to remove.
# GNOME stays GNOME: this removes background services, animations and boot overhead only.
#
# Run as root inside the guest (scripts/ubuntu-guest-run.py --script this-file).
set -u
U=${VMABLE_USER:-user}

say() { echo "== $*"; }

say "system services a VM does not need"
# printing, mDNS, colour profiles, modems, Wi-Fi (the VM has a virtual NIC), crash reporters,
# Ubuntu Pro, background package updates, update timers
SYS="cups.service cups-browsed.service cups.socket cups.path
avahi-daemon.service avahi-daemon.socket colord.service ModemManager.service wpa_supplicant.service
rsyslog.service ubuntu-advantage-desktop-daemon.service ubuntu-advantage.service kerneloops.service
whoopsie.service apport.service apport-autoreport.path unattended-upgrades.service packagekit.service
fwupd.service fwupd-refresh.timer apt-daily.timer apt-daily-upgrade.timer man-db.timer motd-news.timer
update-notifier-download.timer update-notifier-motd.timer snapd.service snapd.socket snapd.seeded.service
kdump-tools.service networkd-dispatcher.service e2scrub_reap.service"
for u in $SYS; do
  systemctl list-unit-files "$u" --no-legend 2>/dev/null | grep -q . || continue
  systemctl disable "$u" >/dev/null 2>&1; systemctl mask "$u" >/dev/null 2>&1 && echo "  masked $u"
done

say "session services a VM does not need"
# calendar/contacts backends, file indexer, phone/camera volume monitors, smartcard, WWAN,
# printer notifications, USB protection, sharing
USR="evolution-addressbook-factory.service evolution-calendar-factory.service evolution-source-registry.service
localsearch-3.service tracker-miner-fs-3.service tracker-extract-3.service localsearch-control-3.service
gvfs-afc-volume-monitor.service gvfs-gphoto2-volume-monitor.service gvfs-mtp-volume-monitor.service
gvfs-goa-volume-monitor.service
org.gnome.SettingsDaemon.Smartcard.service org.gnome.SettingsDaemon.Wwan.service
org.gnome.SettingsDaemon.PrintNotifications.service org.gnome.SettingsDaemon.UsbProtection.service
org.gnome.SettingsDaemon.Sharing.service"
for u in $USR; do
  systemctl --global list-unit-files "$u" --no-legend 2>/dev/null | grep -q . || continue
  systemctl --global mask "$u" >/dev/null 2>&1 && echo "  masked (user) $u"
done

say "autostart entries"
H=$(getent passwd "$U" | cut -d: -f6)
install -d -o "$U" -g "$U" "$H/.config/autostart"
for f in org.gnome.Software.desktop update-notifier.desktop org.gnome.Evolution-alarm-notify.desktop \
         gnome-software-service.desktop tracker-miner-fs-3.desktop localsearch-3.desktop \
         snap-userd-autostart.desktop ubuntu-advantage-notification.desktop; do
  [ -f "/etc/xdg/autostart/$f" ] || continue
  printf '[Desktop Entry]\nType=Application\nName=%s\nHidden=true\n' "$f" > "$H/.config/autostart/$f"
  chown "$U:$U" "$H/.config/autostart/$f"; echo "  hidden $f"
done

say "GNOME settings"
# No animations: every frame of an animation is drawn by gnome-shell running under TCG.
# No screen blanking/lock/suspend: waking the VM back up is slow and a suspended guest looks hung.
# Written as system defaults (dconf "local" database), so they apply without a running session.
install -d /etc/dconf/profile /etc/dconf/db/local.d
grep -qs '^system-db:local' /etc/dconf/profile/user || printf 'user-db:user\nsystem-db:local\n' > /etc/dconf/profile/user
cat > /etc/dconf/db/local.d/00-vmable <<'EOF2'
[org/gnome/desktop/interface]
enable-animations=false

# (reading the emoji dictionary takes two minutes of a whole virtual CPU; this way it is read when it is first used)
[desktop/ibus/panel/emoji]
load-emoji-at-startup=false

[org/gnome/desktop/search-providers]
disable-external=true

[org/gnome/desktop/session]
idle-delay=uint32 0

[org/gnome/desktop/screensaver]
lock-enabled=false

[org/gnome/settings-daemon/plugins/power]
sleep-inactive-ac-type='nothing'
sleep-inactive-battery-type='nothing'

[org/gnome/desktop/privacy]
report-technical-problems=false

[org/gnome/shell]
# Desktop icons (DING) take longer than its start-up watchdog under TCG: gnome-shell killed and
# relaunched it every few seconds (509 times in one boot), each launch near 100% of a vCPU.
disabled-extensions=['ding@rastersoft.com']

[org/gnome/software]
download-updates=false
allow-updates=false
download-updates-notify=false
EOF2
dconf update && echo "  dconf defaults written"

say "kernel command line and GRUB"
# crashkernel reserved 320 MB of the VM's 3 GB for kdump; mitigations cost every syscall and
# context switch under TCG and the guest only runs its own code; the recordfail menu waited 30 s
# after every forced stop.
cat > /etc/default/grub.d/99-vmable.cfg <<'EOF'
GRUB_CMDLINE_LINUX_DEFAULT="$(echo "$GRUB_CMDLINE_LINUX_DEFAULT" | sed 's/crashkernel=[^ ]*//g') mitigations=off nowatchdog"
GRUB_CMDLINE_LINUX="$(echo "$GRUB_CMDLINE_LINUX" | sed 's/crashkernel=[^ ]*//g')"
GRUB_TIMEOUT_STYLE=hidden
GRUB_TIMEOUT=0
GRUB_RECORDFAIL_TIMEOUT=0
GRUB_DISABLE_OS_PROBER=true
EOF
for f in /etc/default/grub.d/kdump-tools.cfg; do [ -f "$f" ] && mv "$f" "$f.disabled" && echo "  disabled $f"; done
update-grub 2>&1 | tail -2

say "initramfs"
# The generic initrd is 55 MB and unpacking it under TCG took 1.5 min: build it for this
# machine only (host-only) and use lz4, the cheapest format to unpack.
KV=$(ls /lib/modules | sort -V | tail -1)
if command -v dracut >/dev/null; then
  C=zstd; command -v lz4 >/dev/null && C=lz4
  # plymouth (boot splash) pulls cairo, X11 and fonts into the initrd and animates under TCG
  printf 'hostonly="yes"\nhostonly_cmdline="no"\ncompress="%s"\nomit_dracutmodules+=" plymouth "\n' "$C" > /etc/dracut.conf.d/90-vmable.conf
  [ -f "/boot/initrd.img-$KV.generic" ] || cp -a "/boot/initrd.img-$KV" "/boot/initrd.img-$KV.generic"
  dracut -f "/boot/initrd.img-$KV" "$KV" 2>&1 | tail -2
elif [ -d /etc/initramfs-tools ]; then
  sed -i 's/^MODULES=.*/MODULES=dep/; s/^#\?COMPRESS=.*/COMPRESS=lz4/' /etc/initramfs-tools/initramfs.conf
  update-initramfs -u -k "$KV" 2>&1 | tail -2
fi
ls -la "/boot/initrd.img-$KV"*
command -v lsinitrd >/dev/null && echo "  modules in initrd: $(lsinitrd "/boot/initrd.img-$KV" | grep -c '\.ko')"

say "done"
