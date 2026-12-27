#!/bin/bash
# touched.sh: seconds since a finger was on the tablet's glass (taps sent over adb do not count). Someone may be using it.
# Counted while the tablet is awake: time in deep sleep is not in it, so it can be longer ago than this says.
ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
timeout 10 $ADB shell 'dumpsys power | grep -m1 mLastWakeTime; dumpsys input' 2>/dev/null | python3 -c "
import re,sys
t = sys.stdin.read()
woke, ago = map(int, re.search(r'mLastWakeTime=(\d+) \((\d+) ms ago', t).groups())
# Not the ages printed there: those in the state kept from the last ANR are as old as that ANR.
a = [int(m[1]) // 10**6 for m in re.finditer(r'MotionEvent\(deviceId=[0-9]+, eventTime=(\d+)ns, source=TOUCHSCREEN', t)]
print((woke + ago - max(a)) // 1000 if a else 99999)"
