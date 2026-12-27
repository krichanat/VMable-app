#!/usr/bin/env python3
"""power.py SECONDS [LABEL]: what the tablet draws from its battery now, and who works: CPU time per process and thread,
the clocks of the cores, GPU load. Only reads. The cable must be out, or the current is the charger's."""
import subprocess, sys, re, collections, time, os
ADB = os.environ.get("ADB") or subprocess.check_output([os.path.join(os.path.dirname(os.path.realpath(__file__)), "../sdk"), "platform-tools/adb"], text=True).strip()
secs, label = int(sys.argv[1]), ' '.join(sys.argv[2:])
snap = r'''echo @UP; cat /proc/uptime; echo @FREQ; for p in /sys/devices/system/cpu/cpufreq/policy*; do echo "p $(cat $p/related_cpus)"; cat $p/stats/time_in_state 2>/dev/null; done
echo @PROC; ps -A -T -o PID,TID,TIME+,CMD,NAME; echo @STAT; head -1 /proc/stat'''
loop = f'for i in $(seq 1 {max(1, secs // 2)}); do echo "@B $(dumpsys battery | grep -E "Battery current|^  voltage|USB powered|AC powered" | tr -d "\\n")"; echo "@G $(cat /sys/class/kgsl/kgsl-3d0/gpubusy)"; sleep 1.8; done'
out = subprocess.run([ADB, 'shell', f'{snap}\necho @@\n{loop}\necho @@\n{snap}'], capture_output=True, text=True).stdout
a, mid, b = out.split('@@\n')
def part(t, k): return re.search(rf'@{k}\n(.*?)(?=\n@|\Z)', t, re.S)[1]
def cpu(t):
    r = {}
    for l in part(t, 'PROC').splitlines()[1:]:
        f = l.split(None, 3)
        if len(f) < 4: continue
        v = 0.0
        for x in f[2].split(':'): v = v * 60 + float(x)
        r[f[0], f[1]] = (v, f[3])
    return r
def freq(t):
    r = {}; p = None
    for l in part(t, 'FREQ').splitlines():
        if l.startswith('p '): p = l[2:]; r[p] = {}
        else: k, v = l.split(); r[p][int(k)] = int(v)
    return r
dt = float(part(b, 'UP').split()[0]) - float(part(a, 'UP').split()[0])
ma = [int(x) for x in re.findall(r'Battery current : (-?\d+)', mid)]; mv = [int(x) for x in re.findall(r'  voltage: (\d+)', mid)]
gp = [tuple(map(int, x)) for x in re.findall(r'@G\s+(\d+)\s+(\d+)', mid)]
print(f'== {label} ({dt:.0f} s){"  CABLE IN" if "powered: true" in mid else ""}')
if ma and mv: print(f'battery {sum(ma)/len(ma):.0f} mA, {sum(ma)/len(ma)*sum(mv)/len(mv)/1e6:.2f} W   (readings {sorted(set(ma))})')
if gp: print(f'GPU busy {100*sum(x for x,_ in gp)/max(1,sum(y for _,y in gp)):.0f} %')
fa, fb = freq(a), freq(b)
for p in fb:
    d = {k: fb[p][k] - fa.get(p, {}).get(k, 0) for k in fb[p]}; s = sum(d.values())
    if s: print(f'cores {p}: mean {sum(k*v for k,v in d.items())/s/1e6:.2f} GHz of {max(d)/1e6:.2f}; ' + ', '.join(f'{k/1e6:.1f}:{100*v/s:.0f}%' for k, v in sorted(d.items(), key=lambda x: -x[1])[:4]))
ca, cb = cpu(a), cpu(b); th = {k: (v[0] - ca[k][0] if k in ca else v[0], v[1]) for k, v in cb.items()}
pr = collections.Counter(); nm = {}
for (pid, tid), (v, n) in th.items(): pr[pid] += v; nm[pid] = n.split()[-1] if n.split() else n
print(f'CPU in all {100*sum(pr.values())/dt:.0f} % of one core: ' + ', '.join(f'{nm[p][-28:]} {100*v/dt:.1f}' for p, v in pr.most_common(12) if v > 0))
print('threads: ' + ', '.join(f'{n} {100*v/dt:.1f}' for v, n in sorted(((v, re.sub(r"\s+", "/", n)) for v, n in th.values()), reverse=True)[:14] if v > 0))
