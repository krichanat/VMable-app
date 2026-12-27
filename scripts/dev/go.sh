#!/bin/bash
# go.sh [seconds]: starts the native Ubuntu from the app's home screen (if VMable is what is in front) and shows what happened
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
top=$(timeout 10 $ADB shell 'dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity')
timeout 10 $ADB logcat -c
timeout 15 $ADB shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.vmable.dev/.MainActivity >/dev/null
sleep 1.5
echo "before: $top"; "$D/ui.sh" tap @start
sleep "${1:-6}"
timeout 20 $ADB exec-out screencap -p > $S/now.png
timeout 10 $ADB logcat -d -v time -s VMableScreen VMableLinux VMableDBus VMableStats VmService AndroidRuntime:E DEBUG | tail -${2:-25} | cut -c1-220
