#!/bin/bash
# smooth.sh NAME [trace]: plays a series of touches (overview, grid, spaces, drag) and tells how evenly the panel showed the frames.
# T=1: also a scheduling trace, for sched.py and waits.py
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
three() { echo "swipe=$1/$2:$3/$4:$5/$6:$7"; }      # three fingers so far apart that ColorOS leaves them to the app
case $1 in
    overview) A=$(for i in 1 2 3 4 5 6; do echo tap=80,40 wait=600; done) ;;
    grid) A=$(for i in 1 2 3 4 5 6; do echo tap=82,2040 wait=600; done) ;;
    spaces) A=$(for i in 1 2 3; do three 260 2500,300 1300,300 2000,1100 800,1100 2700,1900 1500,1900; echo wait=500; three 260 800,300 2000,300 1300,1100 2500,1100 600,1900 1800,1900; echo wait=500; done) ;;
    up) A=$(for i in 1 2 3; do three 260 600,1700 600,800 1500,1800 1500,900 2700,1700 2700,800; echo wait=500; three 260 600,500 600,1400 1500,600 1500,1500 2700,500 2700,1400; echo wait=500; done) ;;
    drag) A="swipe=900/${2:-1200,480}:1700,900 swipe=900/1700,900:${2:-1200,480}" ;;
    *) A=$1 ;;
esac
[ "$($D/touched.sh)" -gt ${QUIET:-45} ] || { echo "someone is using the tablet: not measured"; exit 1; }
[ -f $S/fingers.jar ] && [ $D/Fingers.java -ot $S/fingers.jar ] || bash $D/fingers.sh wait=0 >/dev/null
$ADB shell "dumpsys SurfaceFlinger --timestats -clear -enable >/dev/null; ${T:+(sleep 0.6; atrace -t 4 -b 65536 sched freq > /data/local/tmp/trace.txt 2>/dev/null) &} CLASSPATH=/data/local/tmp/vmable-fingers.jar app_process / Fingers $(echo $A) wait=300; dumpsys SurfaceFlinger --timestats -dump -maxlayers 60; dumpsys SurfaceFlinger --timestats -disable >/dev/null; wait" | python3 $D/frames.py $1
if [ -n "$T" ]; then $ADB pull /data/local/tmp/trace.txt $S/trace-$1.txt >/dev/null 2>&1; $ADB shell rm /data/local/tmp/trace.txt; fi
