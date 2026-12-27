#!/bin/bash
# A second monitor for the device, as a window on this PC, over adb (also wirelessly):  scripts/dev/monitor.sh [WIDTHxHEIGHT] [DPI]
# It is like one on a cable: a copy of the device's screen, until an app such as VMable's Ubuntu draws on it by itself.
# Closing the window or Ctrl+C pulls it out; F: full screen. Needs ffplay (FFmpeg). The picture only: no sound, and the PC's mouse does
# nothing there. The device's settings stay as they are.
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
# -T: the video comes through as it is, and what is said beside it stays apart
exec {video}< <(exec "$ADB" shell -T "CLASSPATH=/data/local/tmp/vmable-monitor.jar exec app_process / Monitor ${size%x*} ${size#*x} ${2:-160}" </dev/null)
adb=$!; trap 'kill $adb 2>/dev/null' EXIT       # adb would not notice that the window is closed, and the device would go on
ffplay -hide_banner -loglevel error -f h264 -probesize 32 -analyzeduration 0 -fflags nobuffer -flags low_delay -vf setpts=0 \
    -window_title "Second monitor" -x 1280 -y $((1280 * ${size#*x} / ${size%x*})) -i - <&"$video"
