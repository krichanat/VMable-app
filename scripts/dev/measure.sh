#!/bin/bash
# measure.sh drag|overview|grid: scheduling trace of the action + how the panel showed the frames
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
L=$($ADB shell dumpsys SurfaceFlinger --list | grep -oE "Ubuntu picture#[0-9]+" | tail -1)
case $1 in
  drag) G='input swipe 1200 480 1700 900 900; input swipe 1700 900 1200 480 900';;
  overview) G='for i in 1 2 3; do input tap 80 40; sleep 0.45; done';;
  grid) G='for i in 1 2 3; do input tap 82 2040; sleep 0.45; done';;
esac
$ADB shell "dumpsys SurfaceFlinger --latency-clear '$L'; (sleep 0.3; $G) & atrace -t 2 -b 65536 sched freq > /data/local/tmp/trace.txt 2>/dev/null; wait"
echo "== $1: on the panel: $($D/lat.sh "$L")"
$ADB pull /data/local/tmp/trace.txt $S/trace-$1.txt >/dev/null 2>&1; $ADB shell rm /data/local/tmp/trace.txt
python3 $D/sched.py $S/trace-$1.txt
