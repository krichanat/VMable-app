#!/usr/bin/env python3
"""sched.py trace.txt [first-seconds count]: where the desktop's threads spent their time, and a timeline of frames."""
import re, sys, collections
line = re.compile(r'^\s*(.+)-(\d+)\s+\(\s*([\d-]+)\)\s+\[(\d+)\]\s+\S+\s+([\d.]+): (\w+): (.*)$')
sw = re.compile(r'prev_comm=(.*) prev_pid=(\d+) prev_prio=(\d+) prev_state=(\S+) ==> next_comm=(.*) next_pid=(\d+) next_prio=(\d+)')
wk = re.compile(r'comm=(.*) pid=(\d+) prio=(\d+)')
fr = re.compile(r'state=(\d+) cpu_id=(\d+)')
names, run, on, runs, woke, waits, freq, wakes = {}, {}, {}, collections.defaultdict(list), {}, collections.defaultdict(list), collections.defaultdict(list), []
busy = collections.Counter(); t0 = t1 = None
for l in open(sys.argv[1], errors='replace'):
    m = line.match(l)
    if not m: continue
    task, pid, tgid, cpu, t, ev, rest = m.groups(); t = float(t); cpu = int(cpu); pid = int(pid)
    t0 = t0 or t; t1 = t
    if ev == 'sched_switch':
        s = sw.match(rest)
        if not s: continue
        pc, pp, _, st, nc, np, _ = s.groups(); pp, np = int(pp), int(np)
        names[pp], names[np] = pc, nc
        if pp in on: runs[pp].append((on[pp], t, cpu, st)); busy[pp] += t - on[pp]; del on[pp]
        if st.startswith('R') and pp: woke[pp] = (t, 'preempted by ' + nc)
        on[np] = t
        if np in woke: waits[np].append((woke[np][0], t, cpu, woke[np][1])); del woke[np]
    elif ev in ('sched_waking',):
        w = wk.match(rest)
        if w and int(w[2]) not in on:
            woke.setdefault(int(w[2]), (t, 'woken by ' + task)); wakes.append((t, pid, task, int(w[2])))
    elif ev == 'cpu_frequency':
        f = fr.match(rest)
        if f: freq[int(f[2])].append((t, int(f[1])))
def khz(cpu, t):
    r = 0
    for a, f in freq[cpu]:
        if a > t: break
        r = f
    return r / 1e6
span = t1 - t0
print('%.2f s; busiest:' % span, ', '.join('%s-%d %.0f%%' % (names[p], p, 100 * b / span) for p, b in busy.most_common(16) if p))
gs = [p for p, n in names.items() if n == 'gnome-shell']
main = max(gs, key=lambda p: busy[p]); kms = [p for p, n in names.items() if n == 'KMS thread'][0]
scr = [p for p, n in names.items() if n == 'vmable-screen'][0]
for p in [main, kms, scr] + [p for p, n in names.items() if n.startswith(('gnome-shel:', 'Mutter Input'))]:
    w = [b - a for a, b, *_ in waits[p]]; r = [(b - a, c, khz(c, a)) for a, b, c, _ in runs[p]]
    tot = sum(x for x, *_ in r) or 1e-9
    print('%-16s ran %6.1f ms at %.2f GHz on cores %s; waited %5.1f ms (worst %.1f)' % (names[p], tot * 1e3, sum(x * f for x, _, f in r) / tot,
          dict(sorted((c, round(1e3 * sum(x for x, k, _ in r if k == c))) for c in {c for _, c, _ in r})), sum(w) * 1e3, max(w or [0]) * 1e3))
commits = [t for t, p, _, q in wakes if p == kms and q == scr]; flips = [t for t, p, _, q in wakes if p == scr and q == kms]
c = []
for t in commits:
    if not c or t - c[-1] > .003: c.append(t)
d = [round((b - a) * 1e3, 1) for a, b in zip(c, c[1:])]
print(len(c), 'commits; gaps ms:', d)
if len(sys.argv) > 2:
    a = t0 + float(sys.argv[2]); b = a + float(sys.argv[3]) / 1000
    ev = [(x, 'COMMIT') for x in c if a <= x <= b] + [(x, 'flip event') for x in flips if a <= x <= b]
    for p in (main, kms, scr):
        ev += [(x, '%-14s ran %.2f ms on cpu%d at %.2f GHz, then %s' % (names[p], (y - x) * 1e3, k, khz(k, x), s)) for x, y, k, s in runs[p] if a <= x <= b and y - x > 5e-5]
        ev += [(x, '%-14s waited %.2f ms for cpu%d (%s)' % (names[p], (y - x) * 1e3, k, s)) for x, y, k, s in waits[p] if a <= x <= b and y - x > 3e-4]
    for x, s in sorted(ev): print('%8.2f  %s' % ((x - t0) * 1e3, s))
