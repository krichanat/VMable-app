# on the tablet: opens a submenu again and again; stops and leaves it open when the menu behind it has the wrong colour
px() { screencap /data/local/tmp/h.raw; dd if=/data/local/tmp/h.raw bs=4 skip=$((4 + $2 * 3000 + $1)) count=1 2>/dev/null | od -An -tu1 | tr -s ' '; }
i=0; end=$(($(date +%s) + ${1:-45}))
while [ $(date +%s) -lt $end ]; do
  i=$((i+1)); case $((i%3)) in 0) at="2420 577";; 1) at="2889 427";; 2) at="2420 427";; esac
  dumpsys window | grep -m1 mCurrentFocus | grep -q VmDisplayActivity || { echo "round $i: something else is in front"; break; }
  input tap 2910 40; sleep 0.7; input tap $at; sleep 0.5; c=$(px 2000 190)
  case "$c" in *" 153 153 153"*) ;; *) echo "round $i at $at: colour $c"; [ "$(echo $c | cut -d' ' -f1)" -gt 200 ] && { echo "WRONG, left open"; break; };; esac
  input keyevent ESCAPE; sleep 0.25; input keyevent ESCAPE; sleep 0.3
done
rm -f /data/local/tmp/h.raw; echo "$i rounds"
