#!/bin/sh
# VMable guest tools for Linux: installs the clipboard extension for GNOME Shell for every user.
# Run from the VMable Tools drive:  sh install.sh   (asks for your password once)
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
UUID=vmable-clipboard@vmable.dev
if [ "$(id -u)" != 0 ]; then exec sudo sh "$0" "$@"; fi

if [ -d /usr/share/gnome-shell ]; then
    rm -rf "/usr/share/gnome-shell/extensions/$UUID"
    mkdir -p /usr/share/gnome-shell/extensions
    cp -r "$HERE/$UUID" /usr/share/gnome-shell/extensions/
    chmod -R a+rX "/usr/share/gnome-shell/extensions/$UUID"
    # Turned on by default for every user (dconf system database; a user's own list still wins).
    mkdir -p /etc/dconf/profile /etc/dconf/db/local.d
    [ -f /etc/dconf/profile/user ] || printf 'user-db:user\nsystem-db:local\n' > /etc/dconf/profile/user
    printf "[org/gnome/shell]\nenabled-extensions=['%s']\n" "$UUID" > /etc/dconf/db/local.d/10-vmable-clipboard
    dconf update 2>/dev/null || true
    # Users who already changed their extension list: add it to theirs too.
    if [ -n "$SUDO_USER" ] && command -v gnome-extensions >/dev/null; then
        sudo -u "$SUDO_USER" env DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$(id -u "$SUDO_USER")/bus" \
            gnome-extensions enable "$UUID" 2>/dev/null || true
    fi
    echo "VMable clipboard installed. Log out and back in (or restart the VM) to start it."
else
    echo "GNOME Shell not found: the VMable clipboard currently needs a GNOME desktop." >&2
    exit 1
fi
