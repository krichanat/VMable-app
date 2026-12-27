#!/usr/bin/env python3
"""late.py trace.txt [period ms]: for every late frame of the desktop, what its threads did in the meantime"""
import re, sys, collections
line = re.compile(r'^\s*(.+)-(\d+)\s+\(\s*([\d-]+)\)\s+\[(\d+)\]\s+\S+\s+([\d.]+): (\w+): (.*)$')
sw = re.compile(r'prev_comm=(.*) prev_pid=(\d+) prev_prio=(\d+) prev_state=(\S+) ==> next_comm=(.*) next_pid=(\d+) next_prio=(\d+)')
wk = re.compile(r'comm=(.*) pid=(\d+) prio=(\d+)')
fr = re.compile(r'state=(\d+) cpu_id=(\d+)')
P = float(sys.argv[2]) / 1000 if len(sys.argv) > 2 else 1 / 120
names, tg, on, run, wait, woke, freq, wakes = {}, {}, {}, collections.defaultdict(list), collections.defaultdict(list), {}, collections.defaultdict(list), []
t0 = None
for l in open(sys.argv[1], errors='replace'):
    m = line.match(l)
    if not m: continue
    task, pid, tgid, cpu, t, ev, rest = m.groups(); t = float(t); cpu = int(cpu); pid = int(pid); t0 = t0 or t
    if tgid.strip('-').isdigit() if tgid else False: tg[pid] = int(tgid)
    if ev == 'sched_switch':
        s = sw.match(rest)
        if not s: continue
        pc, pp, _, st, nc, np, _ = s.groups(); pp, np = int(pp), int(np); names[pp], names[np] = pc, nc
        if pp in on: run[pp].append((on.pop(pp), t, cpu, st))
        if st.startswith('R') and pp: woke[pp] = (t, 'preempted by ' + nc)
        on[np] = t
        if np in woke: a, why = woke.pop(np); wait[np].append((a, t, cpu, why))
    elif ev == 'sched_waking':
        w = wk.match(rest)
        if w:
            wakes.append((t, pid, int(w[2])))
            if int(w[2]) not in on: woke.setdefault(int(w[2]), (t, 'woken by ' + task))
    elif ev == 'cpu_frequency':
        f = fr.match(rest)
        if f: freq[int(f[2])].append((t, int(f[1])))
def ghz(cpu, t):
    r = 0
    for a, f in freq[cpu]:
        if a > t: break
        r = f
    return r / 1e6
inside = lambda L, a, b: sum(max(0, min(b, y) - max(a, x)) for x, y, *_ in L)
who = lambda n: [p for p, x in names.items() if x == n]
busy = lambda p: sum(y - x for x, y, *_ in run[p])
main = max(who('gnome-shell'), key=busy); kms = max(who('KMS thread'), key=busy); scr = max(who('vmable-screen'), key=busy); sq = max(who('gnome-shel:sq0') or [0], key=busy)
c = []
for t, p, q in wakes:
    if p == kms and q == scr and (not c or t - c[-1] > .003): c.append(t)
kinds = collections.Counter(); shown = 0
for a, b in zip(c, c[1:]):
    g = b - a
    if not P * 1.5 < g < .13: continue
    r = [(x, y, k) for x, y, k, _ in run[main] if y > a and x < b]
    cpu = inside(run[main], a, b); w = inside(wait[main], a, b); kw = inside(wait[kms], a, b); sr = inside(run[sq], a, b); qw = inside(wait[sq], a, b); sw_ = inside(wait[scr], a, b)
    f = sum((min(b, y) - max(a, x)) * ghz(k, x) for x, y, k in r) / cpu if cpu else 0
    idle = g - cpu - w
    kind = 'shell computes' if cpu > .6 * g else 'waits for a core' if w + kw + qw > .3 * g else 'shell asleep'
    kinds[kind] += 1
    others = collections.Counter()
    for p in run:
        if p in (main, kms, scr, sq) or not p or tg.get(p) not in (tg.get(main), *[tg.get(q) for q in names if names[q].startswith(('gnome-control', 'nautilus', 'gjs', 'Xwayland', 'chrome', 'gnome-term', 'ptyxis'))]): continue
        o = inside(run[p], a, b)
        if o > .001: others['%s-%d' % (names[p], p)] += o * 1e3
    if shown < 28:
        print('%8.1f gap %5.1f ms: shell ran %5.1f at %.1f GHz, waited %4.1f, slept %5.1f | sq0 ran %4.1f waited %4.1f | KMS waited %4.1f | screen waited %4.1f | %s %s' % ((a - t0) * 1e3, g * 1e3, cpu * 1e3, f, w * 1e3, idle * 1e3, sr * 1e3, qw * 1e3, kw * 1e3, sw_ * 1e3, kind,
              ', '.join('%s %.0f' % x for x in others.most_common(3))))
        shown += 1
n = sum(1 for a, b in zip(c, c[1:]) if b - a < .13)
print(n, 'frames,', sum(kinds.values()), 'late:', dict(kinds))
per = [inside(run[main], a, b) * 1e3 for a, b in zip(c, c[1:]) if b - a < P * 1.5]
if per: per.sort(); print('shell per frame on time: median %.1f ms, 90%% %.1f' % (per[len(per) // 2], per[int(len(per) * .9)]))
