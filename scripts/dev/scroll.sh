#!/bin/bash
# scroll.sh: swipes over a long list in the live Ubuntu session and tells how evenly it followed (scroll.py)
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev}; export VMABLE_TMP=$S
mkdir -p "$S"
case $("$D/ui.sh" top 2>/dev/null) in *VmDisplayActivity) ;; *) echo "Ubuntu's screen is not in front"; exit 1;; esac
[ "$("$D/touched.sh")" -gt 45 ] || { echo "someone is using the tablet: not measured"; exit 1; }
"$D/../nsh.py" -i 'mkdir -p u/tmp/dbg && cat > u/tmp/dbg/scroll.py' < "$D/scroll.py"
"$D/in.sh" 20 'python3 /tmp/dbg/scroll.py 15 /tmp/dbg/scroll.log' & sleep 4
U=swipe=700/1500,1700:1500,700 V=swipe=700/1500,700:1500,1700
bash "$D/fingers.sh" $U wait=1300 $V wait=1300 $U wait=1300 $V wait=1300
wait
"$D/../nsh.py" 'cat u/tmp/dbg/scroll.log' > "$S/scroll.log"
python3 "$D/scroll.py" -r "$S/scroll.log"
