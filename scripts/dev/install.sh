#!/bin/bash
# install.sh: ends Ubuntu, puts the current debug build on the tablet and answers ColorOS's question about it. go.sh starts Ubuntu again.
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
# Shut down from the app's home page, as a person would: an end nobody ordered opens the app's log page.
for i in 1 2 3; do [ "$($D/ui.sh top 2>/dev/null)" = "com.vmable.dev/.ui.display.VmDisplayActivity" ] && { $ADB shell input keyevent BACK; sleep 1; }; done
case $($D/ui.sh top 2>/dev/null) in com.vmable.dev/*) $D/ui.sh tap @shut_down >/dev/null;; esac
scripts/nsh.py 'for i in 1 2 3 4 5 6 7 8 9 10 11 12; do pgrep -f vmable-session >/dev/null || break; sleep 0.4; done
pkill -TERM -f "^/bin/bash /usr/local/bin/vmable-session"; sleep 0.5; pgrep -f vmable-session | wc -l' | sed 's/^/sessions left: /'
$ADB install -r android/app/build/outputs/apk/debug/app-debug.apk > "$S/install.log" 2>&1 & p=$!
for i in $(seq 1 14); do
    sleep 2; kill -0 $p 2>/dev/null || break
    [ $i -ge 4 ] || continue
    timeout 15 $ADB shell 'uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml; rm -f /sdcard/ui.xml' > "$S/ui.txt"
    read -r x y < <(python3 - "$S/ui.txt" <<'P'
import re,sys
t=open(sys.argv[1]).read()
for w in ('Continue installation','Continue','Install anyway','Install','ติดตั้งต่อ','ดำเนินการติดตั้งต่อ','ดำเนินการต่อ','ติดตั้ง'):
    m=re.search(r'text="%s"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'%w,t)
    if m: print((int(m[1])+int(m[3]))//2,(int(m[2])+int(m[4]))//2); break
else: print(0,0)
P
)
    [ "$x" != 0 ] && { echo "answered at $x $y"; $ADB shell input tap $x $y; }
done
wait $p; tail -n 2 "$S/install.log"
