#!/bin/bash
# A second monitor for the device, as a window on this PC, over adb (also wirelessly):  scripts/dev/monitor.sh [WIDTHxHEIGHT] [DPI]
# Open Ubuntu's desktop in VMable: GNOME gets it like a monitor on a cable. Closing the window or Ctrl+C pulls it out.
# Needs scrcpy. The picture only: no sound, no clipboard, and the PC's mouse does nothing there. The device's settings stay as they are.
cd "$(dirname "$0")" || exit
SDK=$("$(dirname "$(readlink -f "$0")")/../sdk"); T=${VMABLE_TMP:-/tmp/vmable-dev}; J=${JAVA_HOME:-/snap/android-studio/current/jbr}
export ADB=${ADB:-$SDK/platform-tools/adb}
size=${1:-1920x1080}
if [ ! -f "$T/monitor.jar" ] || [ Monitor.java -nt "$T/monitor.jar" ]; then
    mkdir -p "$T/monitor"
    "$J/bin/javac" -nowarn -source 11 -target 11 -cp "$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -n 1)" -d "$T/monitor" Monitor.java 2>&1 | grep -v "^warning\|^[0-9]* warning" >&2
    PATH=$J/bin:$PATH "$(ls -d "$SDK"/build-tools/*/d8 | sort -V | tail -n 1)" --min-api 33 --output "$T/monitor.jar" "$T"/monitor/*.class || exit
fi
"$ADB" push "$T/monitor.jar" /data/local/tmp/vmable-monitor.jar >/dev/null || exit
coproc MON { exec "$ADB" shell "CLASSPATH=/data/local/tmp/vmable-monitor.jar app_process / Monitor ${size%x*} ${size#*x} ${2:-160}" 2>&1; }
pid=$MON_PID; trap 'kill $pid 2>/dev/null' EXIT
while read -r -t 20 -u "${MON[0]}" line; do
    case $line in "display "*) id=${line#display }; break ;; *) echo "$line" >&2 ;; esac
done
[ -n "$id" ] || { echo "Android gave no display" >&2; exit 1; }
echo "display ${id//[^0-9]/}, $size"
scrcpy --display-id="${id//[^0-9]/}" --no-audio --no-control --max-fps=60 --video-bit-rate=16M --window-title="VMable: second monitor" --window-width=1280
