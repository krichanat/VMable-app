#!/bin/bash
# in.sh SECONDS 'command': run it inside the live desktop session
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
U=$($ADB shell pm list packages -U com.vmable.dev </dev/null | grep -om1 '[0-9]*$')       # the app's user, and so Ubuntu's
UENV="VK_DRIVER_FILES=/opt/vmable/mesa/share/vulkan/icd.d/freedreno_icd.armv8.2-a.json WAYLAND_DISPLAY=wayland-0 DISPLAY=:0 DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/$U/bus LIBVA_DRIVER_NAME=vmable LIBVA_DRIVERS_PATH=/usr/local/lib/vmable/dri XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=ubuntu:GNOME XDG_DATA_DIRS=/usr/share/ubuntu:/usr/share/gnome:/usr/local/share:/usr/share XDG_CONFIG_DIRS=/etc/xdg/xdg-ubuntu:/etc/xdg" \
    timeout $(($1 + 8)) scripts/ush "export XAUTHORITY=\$(ls -t /run/user/*/.mutter-Xwaylandauth.* | head -n 1); timeout $1 bash -c $(printf %q "$2")"
