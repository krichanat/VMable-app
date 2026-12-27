#!/usr/bin/env python3
"""waits.py trace.txt [min ms]: the long waits for a core of the desktop's threads, and who had that core meanwhile"""
import re, sys, collections
line = re.compile(r'^\s*(.+)-(\d+)\s+\(\s*([\d-]+)\)\s+\[(\d+)\]\s+\S+\s+([\d.]+): (\w+): (.*)$')
sw = re.compile(r'prev_comm=(.*) prev_pid=(\d+) prev_prio=(\d+) prev_state=(\S+) ==> next_comm=(.*) next_pid=(\d+) next_prio=(\d+)')
wk = re.compile(r'comm=(.*) pid=(\d+) prio=(\d+) target_cpu=(\d+)')
mn = float(sys.argv[2]) / 1000 if len(sys.argv) > 2 else .004
want = ('gnome-shell', 'KMS thread', 'vmable-screen', 'gnome-shel:', 'Mutter Input', 'surfaceflinger')
cur, segs, woke, t0, out, prio = {}, collections.defaultdict(list), {}, None, [], {}
for l in open(sys.argv[1], errors='replace'):
    m = line.match(l)
    if not m: continue
    task, pid, tgid, cpu, t, ev, rest = m.groups(); t = float(t); cpu = int(cpu); t0 = t0 or t
    if ev == 'sched_switch':
        s = sw.match(rest)
        if not s: continue
        pc, pp, ppr, st, nc, np, npr = s.groups(); pp, np = int(pp), int(np); prio[np] = int(npr)
        if cpu in cur: segs[cpu].append((cur[cpu][0], t, cur[cpu][1], cur[cpu][2], cur[cpu][3]))
        cur[cpu] = (t, nc, np, int(npr))
        if st.startswith('R') and pp: woke[pp] = (t, 'preempted by ' + nc, cpu)
        if np in woke:
            a, why, c = woke.pop(np)
            if t - a >= mn and nc.startswith(want): out.append((a, t, nc, np, int(npr), cpu, why))
    elif ev in ('sched_waking', 'sched_wakeup'):
        w = wk.match(rest)
        if w and all(int(w[2]) != c[2] for c in cur.values()): woke.setdefault(int(w[2]), (t, 'woken by ' + task, int(w[4])))
for a, b, n, p, pr, cpu, why in out:
    h = collections.Counter()
    for x, y, c, q, qp in segs[cpu]:
        o = min(b, y) - max(a, x)
        if o > 0: h['%s-%d(prio %d)' % (c, q, qp)] += o * 1e3
    idle = {}
    for k in segs:
        z = sum(max(0, min(b, y) - max(a, x)) for x, y, c, q, qp in segs[k] if q == 0)
        idle[k] = '%d%%' % (100 * z / (b - a))
    print('%7.1f ms: %s (prio %d) waited %.1f ms for cpu%d (%s); there: %s; other cores idle: %s' % ((a - t0) * 1e3, n, pr, (b - a) * 1e3, cpu, why, ', '.join('%s %.1f' % x for x in h.most_common(5)), idle))
