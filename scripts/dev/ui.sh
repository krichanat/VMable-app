#!/bin/bash
# ui.sh tap TEXT | shot NAME | texts : small helpers for the tablet's screen. tap @name: that text of the app, in Thai or English
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
dump() { timeout 20 $ADB shell 'uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml' > $S/ui.txt; }
case $1 in
tap) dump; read -r x y < <(python3 - "$S/ui.txt" "$2" <<'P'
import re,sys,html,glob
t=html.unescape(open(sys.argv[1]).read())
want=[sys.argv[2]]
if want[0][0]=='@':
    want=[html.unescape(m[1]) for f in glob.glob('android/app/src/main/res/values*/strings.xml') for m in re.finditer(r'<string name="%s"[^>]*>(.*?)</string>'%want[0][1:],open(f).read())]
for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',t):
    if m[1] in want or m[2] in want: print((int(m[3])+int(m[5]))//2,(int(m[4])+int(m[6]))//2); break
else: print("0 0")
P
); echo "tap '$2' at $x $y"; : > $S/ui.txt; timeout 5 $ADB shell rm -f /sdcard/ui.xml; [ "$x" != 0 ] && timeout 8 $ADB shell input tap $x $y;;
shot) timeout 20 $ADB exec-out screencap -p > $S/$2.png; python3 -c "
from PIL import Image; import sys
im=Image.open('$S/$2.png'); im.resize((im.width//2,im.height//2)).save('$S/$2.png')";;
texts) case $($0 top 2>/dev/null) in com.vmable.dev/*) ;; *) echo "(not VMable: not read)"; exit;; esac
dump; python3 - "$S/ui.txt" <<'P'
import re,sys,html
t=html.unescape(open(sys.argv[1]).read())
print([ (m[1] or m[2])[:90] for m in re.finditer(r'text="([^"]*)"[^>]*?content-desc="([^"]*)"',t) if m[1] or m[2]])
P
;;
top) timeout 8 $ADB shell 'dumpsys activity activities | grep -m1 topResumedActivity' | grep -o 'com[^ ]*';;
esac
