#!/bin/bash
# lat.sh LAYER: times between the last frames the panel showed of a layer
D=$(dirname "$(readlink -f "$0")") S=${VMABLE_TMP:-/tmp/vmable-dev} ADB=${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}
mkdir -p "$S"; cd "$D/../.."
$ADB shell "dumpsys SurfaceFlinger --latency '$1'" | python3 -c "
import sys
l=[x.split() for x in sys.stdin.read().split('\n') if x.strip()]
print('panel period %.2f ms'%(int(l[0][0])/1e6),end='; ')
t=[int(x[1]) for x in l[1:] if len(x)==3 and 0<int(x[1])<2**62]
d=[(b-a)/1e6 for a,b in zip(t,t[1:]) if b>a]
if d:
    import collections
    s=sorted(d); print(len(d),'frames; median %.1f  90%% %.1f  99%% %.1f ms'%(s[len(s)//2],s[int(len(s)*.9)],s[int(len(s)*.99)]), sorted(collections.Counter(round(x/6.94) for x in d).items()))
else: print('no frames')"
