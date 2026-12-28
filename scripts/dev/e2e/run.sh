#!/bin/bash
# The app on this PC, without a device: its own Kotlin code under Robolectric, in a copy of android/ where sync.py replaces only
# what Android itself would give (the native library, the socket to D-Bus).
#   run.sh desktop [Typing Gestures Windows Files Both Shared]   fingers, keyboards, mouse, volume, and what Android and Ubuntu share, with a real GNOME, our extension and real
#                                                    programs behind the app's screen; one GNOME without a screen for each (nest.sh)
#   run.sh pictures [Look Old]                       every page on a tablet and a phone, in Thai and in English: $W/out/*.png
#   run.sh sheet OUT WIDTH NAME...                   such pictures side by side: $W/OUT.png
# W=$VMABLE_TMP/e2e holds everything and may be deleted. MORE="NAME=value": for gnome-shell, such as CLUTTER_DEBUG=gestures.
# Needs GNOME 51, Chrome, zenity and ptyxis here. The first time it fetches Robolectric's Android (200 MB).
D=$(dirname "$(readlink -f "$0")"); cd "$D/../../.." || exit; R=$PWD; W=${VMABLE_TMP:-/tmp/vmable-dev}/e2e
export HOST=pc E2E_REPO=$R E2E_NESTS=$W E2E_OUT=$W/out E2E_M2=$W/m2 E2E_TMP=$R/vm/e2e-tmp JAVA_HOME=${JAVA_HOME:-/snap/android-studio/current/jbr}
mkdir -p "$W/out" "$E2E_TMP"

gradle() {      # TEST CLASS...
    python3 "$D/sync.py" "$R" "$W/android" || exit
    rm -f "$W"/android/app/build/test-results/testDebugUnitTest/*.xml       # or those of the last time are shown when this one does not end
    ( set -f; cd "$W/android" && timeout "${T:-590}" ./gradlew :app:testDebugUnitTest --console=plain -q $(printf -- '--tests *.%s* ' "$@") ) >"$W/gradle.txt" 2>&1; status=$?
    grep -E "^e: |tests completed|FAILED" "$W/gradle.txt" | head -n 20
    return $status
}
nest() {        # a GNOME for one class
    export VMABLE_TMP=$W/$1; H=$VMABLE_TMP/nest/home
    scripts/dev/nest.sh stop >/dev/null 2>&1
    rm -rf "$H/.config/dconf" "$H/.local/share/gvfs-metadata" "$H/.local/share/Trash" "$H/Desktop"
    mkdir -p "$H/Desktop" "$H/.config"; echo 'XDG_DESKTOP_DIR="$HOME/Desktop"' >"$H/.config/user-dirs.dirs"; cp "$D"/pages/*.html "$VMABLE_TMP/nest/"
    if [ "$1" = Files ]; then for f in one two three; do echo $f >"$H/Desktop/$f.txt"; done; fi
    WITH="${MORE:-A=1} LD_PRELOAD=$W/cancel.so:$W/fixes.so VMABLE_CANCEL=$VMABLE_TMP/nest/cancel XDG_DATA_DIRS=$W/data:/usr/share/ubuntu:/usr/share/gnome:/usr/local/share:/usr/share" \
        scripts/dev/nest.sh start 1600x1000 1 2>&1 | grep "^display"
}

case $1 in
desktop)
    shift; [ $# -gt 0 ] || set -- Typing Gestures Windows Files Both Shared
    gcc -O2 -shared -fPIC "$D/cancel.c" -o "$W/cancel.so" &&
        gcc -O2 -shared -fPIC -idirafter vm/native/sysroot/usr/include native/kms/finger-fixes.c native/kms/finger-mouse.c -o "$W/fixes.so" -lm || exit
    mkdir -p "$W/data/gnome-shell/extensions" "$W/data/applications" "$W/bin"; ln -sfn "$R/native/guest/usr/local/share/gnome-shell/extensions/vmable@vmable.dev" "$W/data/gnome-shell/extensions/vmable@vmable.dev"
    mkdir -p "$W/data/gnome-shell/modes"; sed 's/"enabledExtensions": \[/&"vmable@vmable.dev", /' /usr/share/gnome-shell/modes/ubuntu.json >"$W/data/gnome-shell/modes/ubuntu.json"     # as vmable-session does
    ln -sfn "$R/native/guest/usr/local/bin/systemd-run" "$W/bin/systemd-run"        # the terminal wants a systemd of its own session
    if ! command -v dbus-daemon >/dev/null; then                                    # Ubuntu's package, only unpacked
        export BUS=$W/bus/usr/bin; [ -x "$BUS/dbus-daemon" ] || ( mkdir -p "$W/bus" && cd "$W/bus" && apt-get download dbus-daemon && dpkg -x dbus-daemon_*.deb . ) || exit
    fi
    bad=0
    while [ $# -gt 0 ]; do                          # two at a time
        for c in "$1" ${2:+"$2"}; do nest "$c" & done; wait
        T=${T:-200} gradle "$1" ${2:+"$2"} || bad=1
        for c in "$1" ${2:+"$2"}; do
            echo "== $c"; python3 - "$W/android/app/build/test-results/testDebugUnitTest" "$c" <<'P'
import glob, html, re, sys
for p in glob.glob(f"{sys.argv[1]}/*.{sys.argv[2]}.xml"):
    s = open(p).read(); m = re.search(r"<system-out><!\[CDATA\[(.*?)\]\]>", s, re.S); print(m[1] if m else "no output")
    if m := re.search(r'<failure message="(.*?)"', s, re.S): print("FAILURE", html.unescape(m[1])[:600])
P
            VMABLE_TMP=$W/$c scripts/dev/nest.sh stop >/dev/null 2>&1
        done
        shift; [ $# -gt 0 ] && shift
    done
    exit $bad ;;
pictures) shift; [ $# -gt 0 ] || set -- Look Old; gradle "$@"; s=$?; echo "$(ls "$W/out" | wc -l) pictures in $W/out"; exit $s ;;
sheet) shift; exec python3 "$D/sheet.py" "$W" "$@" ;;
*) sed -n '2,/^D=/{/^D=/d;s/^# \?//;p}' "$0" ;;
esac
