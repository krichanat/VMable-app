#!/bin/bash
# watch.sh [SECONDS] [trace]: measures the frames of whatever the user does meanwhile. Touches nothing.
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}; N=${1:-20}
$ADB shell "dumpsys SurfaceFlinger --timestats -clear -enable >/dev/null; ${2:+atrace -t $N -b 98304 sched freq > /data/local/tmp/trace.txt 2>/dev/null &} sleep $N; dumpsys SurfaceFlinger --timestats -dump -maxlayers 60; dumpsys SurfaceFlinger --timestats -disable >/dev/null; wait" | python3 $D/frames.py watch
if [ -n "$2" ]; then $ADB pull /data/local/tmp/trace.txt $S/trace-watch.txt >/dev/null 2>&1; $ADB shell rm /data/local/tmp/trace.txt; fi
