#!/bin/bash
# load.sh PID SECONDS 'adb shell gesture': CPU ms per second of every busy thread of PID, core clocks and GPU clock meanwhile
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
$ADB shell "
snap() { for t in /proc/$1/task/*; do read a b c < \$t/schedstat; read n < \$t/comm; echo \"\${t##*/} \$a \$b \$c \$n\"; done; }
snap > /data/local/tmp/s1; ( $3 ) & 
for i in 1 2 3 4 5 6; do sleep 0.3; for c in 0 2 5 7; do cat /sys/devices/system/cpu/cpu\$c/cpufreq/scaling_cur_freq; done; cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>/dev/null; awk '{print \"psr\", \$39}' /proc/$1/stat; done | tr '\n' ' ' ; echo; wait; snap > /data/local/tmp/s2
echo ===; cat /data/local/tmp/s1; echo ===; cat /data/local/tmp/s2; rm /data/local/tmp/s1 /data/local/tmp/s2" | python3 -c "
import sys
f,a,b=sys.stdin.read().split('===')
print('clocks:',f.strip())
def p(s): return {l.split()[0]:(list(map(int,l.split()[1:4])),' '.join(l.split()[4:])) for l in s.strip().split('\n') if l.strip()}
a,b=p(a),p(b)
for t,(v,n) in sorted(b.items(),key=lambda x:-(x[1][0][0]-a.get(x[0],([0]*3,''))[0][0]))[:9]:
    o=a.get(t,([0]*3,''))[0]; d=[y-x for x,y in zip(o,v)]
    if d[0]>2e6: print('%6s %-16s ran %7.1f ms, waited for a core %6.1f ms, %5d times'%(t,n,d[0]/1e6,d[1]/1e6,d[2]))"
