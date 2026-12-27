#!/bin/bash
# popup-test.sh TIMES [PRELOAD]: on a PC with GNOME 51, a hidden gnome-shell of its own gets a menu that is gone before it is
# drawn. Without finger-fixes.c (built for the PC, as PRELOAD) it dies of SIGSEGV at the first; with it all is well.
D=$(dirname "$(realpath "$0")"); R=$(mktemp -d /tmp/vmable-popup.XXXX); chmod 700 $R; mkdir $R/home; L=$R/shell.log
sed -n '/^<!DOCTYPE/,$p' "$D/popup-test.sh" >$R/bus.conf
export HOME=$R/home XDG_RUNTIME_DIR=$R GSETTINGS_BACKEND=memory DEBUGINFOD_URLS= LIBGL_ALWAYS_SOFTWARE=1 DBUS_SYSTEM_BUS_ADDRESS=unix:path=$R/bus
unset DISPLAY WAYLAND_DISPLAY XAUTHORITY XDG_CONFIG_HOME XDG_DATA_HOME XDG_CACHE_HOME XDG_SESSION_ID
ulimit -c 0
export DBUS_SESSION_BUS_ADDRESS=unix:path=$R/bus
nice -n 19 /snap/core26/848/usr/bin/dbus-daemon --config-file=$R/bus.conf --address=$DBUS_SESSION_BUS_ADDRESS --nofork --nopidfile >$R/bus.log 2>&1 & b=$!
sleep .5
nice -n 19 timeout 70 gdb -q -batch -ex "set startup-with-shell off" -ex "handle SIGUSR1 SIGPIPE nostop noprint pass" ${2:+-ex "set environment LD_PRELOAD $2"} \
  -ex run -ex "bt 16" -ex kill --args /usr/bin/gnome-shell --headless --no-x11 --wayland-display wl-test --virtual-monitor 1280x720 >$L 2>&1 & g=$!
for _ in {1..150}; do [ -S $R/wl-test ] && gdbus introspect --session -d org.gnome.Mutter.RemoteDesktop -o /org/gnome/Mutter/RemoteDesktop >/dev/null 2>&1 && break; sleep .2; done; sleep 3
WAYLAND_DISPLAY=wl-test timeout 40 python3 -I $D/popup-test.py $1 $3
s=$(pgrep -f "^/usr/bin/gnome-shell --headless --no-x11 --wayland-display wl-test" | head -1); [ -n "$s" ] && kill -TERM $s
sleep 1; kill $g $b 2>/dev/null; wait $g 2>/dev/null
grep -nE 'SIGSEGV|SIGABRT|^#' $L | head -20; echo "log $L"
exit
<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN" "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig><type>session</type><listen>unix:tmpdir=/tmp</listen><policy context="default"><allow send_destination="*" eavesdrop="true"/><allow eavesdrop="true"/><allow own="*"/></policy></busconfig>
