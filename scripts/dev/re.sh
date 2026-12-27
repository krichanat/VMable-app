#!/bin/bash
# re.sh [seconds]: shuts the desktop down from the app's home page, starts it again, waits
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
[ "$($D/ui.sh top 2>/dev/null)" = "com.vmable.dev/.ui.display.VmDisplayActivity" ] && { $ADB shell input keyevent BACK; sleep 1; }
case $($D/ui.sh top 2>/dev/null) in *LogActivity) $D/ui.sh tap @back; sleep 0.8;; esac
$D/ui.sh tap @shut_down | grep -v " 0 0" && sleep 2
$D/go.sh "${1:-6}" 4 | tail -4
timeout 15 scripts/nsh.py 'cat u/home/ubuntu/.cache/vmable/shell.log' | sed 's|/data/data/com.vmable.dev/files/u||' > $S/shell.log
