#!/bin/bash
# nest.sh: a second GNOME without a screen, beside the one in use, to try programs without touching that one.
# It has its own home, buses and X server. HOST=pc: on this computer (it has the same GNOME) instead of the tablet.
# WITH="NAME=value …": more variables for that gnome-shell. SERVICES=1 (every time): its system bus is in the place of the real one, which
# must not run, and starts PackageKit and the like, as that one does; polkit.py answers for the app that they may.
#   nest.sh start [WxH] [SCALE]     nest.sh run SECONDS 'command'     nest.sh shot NAME     nest.sh js 'code'     nest.sh stop
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev}
mkdir -p "$S"; cd "$D/../.."
if [ "$HOST" = pc ]; then
    N=$S/nest GPU=
    inside() { timeout "$1" env -u WAYLAND_DISPLAY -u DISPLAY -u XAUTHORITY bash -c "$2"; }
    fetch() { cat "$1"; }
else
    N=/tmp/nest GPU='export VK_DRIVER_FILES=$(echo /opt/vmable/mesa/share/vulkan/icd.d/*.json) MESA_LOADER_DRIVER_OVERRIDE=kgsl; '
    inside() { timeout "$1" scripts/ush "$2"; }
    fetch() { timeout 20 scripts/nsh.py "cat u$1"; }
fi
ENV="N=$N SERVICES=$SERVICES; $GPU"'export HOME=$N/home XDG_RUNTIME_DIR=$N/run; export DBUS_SESSION_BUS_ADDRESS=unix:path=$XDG_RUNTIME_DIR/bus DBUS_SYSTEM_BUS_ADDRESS=unix:path=$([ -n "$SERVICES" ] && echo /run/dbus/system_bus_socket || echo $XDG_RUNTIME_DIR/system_bus)
export XDG_SESSION_ID=9 XDG_SESSION_TYPE=wayland XDG_SESSION_CLASS=user XDG_SESSION_DESKTOP=ubuntu DESKTOP_SESSION=ubuntu XDG_CURRENT_DESKTOP=ubuntu:GNOME GNOME_SHELL_SESSION_MODE=ubuntu XDG_MENU_PREFIX=gnome-
export XDG_DATA_DIRS=/usr/share/ubuntu:/usr/share/gnome:/usr/local/share:/usr/share XDG_CONFIG_DIRS=/etc/xdg/xdg-ubuntu:/etc/xdg SYSTEMD_DEVICE_VERIFY_SYSFS=0
export MOZ_ENABLE_WAYLAND=1 QT_QPA_PLATFORM="wayland;xcb" QT_IM_MODULE=ibus QT_IM_MODULES="wayland;ibus" XMODIFIERS=@im=ibus; unset XDG_CONFIG_HOME XDG_DATA_HOME XDG_CACHE_HOME XDG_STATE_HOME GNOME_SETUP_DISPLAY GTK_MODULES
cd $HOME 2>/dev/null; '
JOIN='export WAYLAND_DISPLAY=wayland-nest DISPLAY=$(cat $N/display) XAUTHORITY=$(ls -t $XDG_RUNTIME_DIR/.mutter-Xwaylandauth.* | head -n 1); '
case $1 in
start)
    CONF=/etc/vmable/system-bus.conf; [ "$HOST" = pc ] && CONF=$PWD/native/guest$CONF
    inside 40 "$ENV"'mkdir -p $N/home/Desktop $XDG_RUNTIME_DIR; chmod 700 $XDG_RUNTIME_DIR; cd $HOME
if [ -n "$SERVICES" ]; then cp '"$CONF"' $N/system.conf; else sed "s,/run/dbus/system_bus_socket,$XDG_RUNTIME_DIR/system_bus,; /servicedir/d" '"$CONF"' >$N/system.conf; fi
cat >$N/go <<X
#!/bin/bash
PATH=$PATH:'"${BUS:-}"'    # BUS: where a dbus-daemon is, if the system has none
dbus-daemon --nofork --nopidfile --config-file=$N/system.conf >$N/system.log 2>&1 &
dbus-daemon --nofork --nopidfile --session --address=$DBUS_SESSION_BUS_ADDRESS >$N/session.log 2>&1 &
sleep 0.5
env '"$WITH"' gnome-shell --headless --unsafe-mode --virtual-monitor '"${2:-1500x1060}"' --wayland-display wayland-nest >$N/shell.log 2>&1
kill %1 %2
X
chmod +x $N/go; setsid nohup $N/go </dev/null >/dev/null 2>&1 & 
for i in $(seq 80); do sleep .25; [ -S $N/run/wayland-nest ] && ls $N/run/.mutter-Xwaylandauth.* >/dev/null 2>&1 && break; done
rm -f $N/display; for i in $(seq 30); do sleep .2; for p in $(pgrep Xwayland); do a=$(tr "\0" " " </proc/$p/cmdline); case $a in *"$N/run"*) echo "$a" | grep -oE " :[0-9]+" | tr -d " " >$N/display;; esac; done; [ -s $N/display ] && break; done
dbus-update-activation-environment WAYLAND_DISPLAY=wayland-nest DISPLAY=$(cat $N/display) XAUTHORITY=$(ls -t $N/run/.mutter-Xwaylandauth.* | head -n 1)
echo "display $(cat $N/display)"; WAYLAND_DISPLAY=wayland-nest gdctl set --logical-monitor --primary --monitor Meta-0 --scale '"${3:-1}"' 2>&1 | tail -n 3; tail -n 5 $N/shell.log | cut -c1-200' ;;
run) inside $(($2 + 10)) "$ENV$JOIN timeout $2 bash -c $(printf %q "$3")" ;;
js) inside 20 "$ENV"'gdbus call --session -d org.gnome.Shell -o /org/gnome/Shell -m org.gnome.Shell.Eval '"$(printf %q "$2")" ;;
shot) inside 25 "$ENV"'rm -f $N/shot.png; gdbus call --session -d org.gnome.Shell.Screenshot -o /org/gnome/Shell/Screenshot -m org.gnome.Shell.Screenshot.Screenshot false false $N/shot.png' &&
    fetch $N/shot.png >"$S/$2.png" && file "$S/$2.png" | cut -c1-160 ;;
stop) inside 20 "N=$N; "'for p in $(pgrep -f "^/bin/bash $N/go"); do s=$(ps -o sid= -p $p); pkill -TERM -s $s; for _ in 1 2 3 4 5 6 7 8; do sleep .1; pgrep -s $s >/dev/null || break; done; pkill -KILL -s $s; done; pgrep -af "$N/" | head' ;;
esac
