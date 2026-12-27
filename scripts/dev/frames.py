#!/usr/bin/env python3
"""frames.py NAME < dumpsys SurfaceFlinger --timestats -dump: how evenly the panel showed the desktop's picture"""
import re, sys
name, gaps, rate = '', None, {}
for l in sys.stdin:
    if l.startswith('layerName'): name = l.split('=', 1)[1].strip()
    if 'Hz' in l and 'displayRefreshRate' in l: hz = l.strip()
    if l.startswith('present2present histogram') and name.startswith('Ubuntu picture'):
        for k, v in re.findall(r'(\d+)ms=(\d+)', next(sys.stdin)): rate[int(k)] = rate.get(int(k), 0) + int(v)
g = {k: v for k, v in rate.items() if v and k < 130}; n = sum(g.values())              # longer: nothing moved
if not n: sys.exit('no frames')
p = max((k for k in g if k < 20), key=lambda k: g[k]); p = {6: 6.94, 7: 6.94, 8: 8.33, 9: 8.33}.get(p, 16.67)
late = sum(v for k, v in g.items() if k > p * 1.5); lost = sum(round(k / p - 1) * v for k, v in g.items() if k > p * 1.5)
print('%-9s %3.0f Hz: %4d frames, %3d late (%4.1f%%), %3d refreshes missed; the late ones in ms: %s' % (sys.argv[1][:9], 1000 / p, n, late, 100 * late / n, lost, ' '.join('%dx%d' % (v, k) for k, v in sorted(g.items()) if k > p * 1.5)))
