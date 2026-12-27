"""scroll.py: how evenly a long list follows the finger (scroll.sh runs both halves).

  scroll.py SECONDS LOG   in Ubuntu: shows the list and writes the time and the position of every picture
  scroll.py -r LOG        on the PC: reads that. A finger that moves evenly must move the list evenly.
"""
import sys


def show(seconds, out):
    import gi
    gi.require_version('Gtk', '4.0')
    from gi.repository import Gtk, GLib
    log = []

    def activate(app):
        w = Gtk.ApplicationWindow(application=app, title='Scroll test')
        w.maximize()
        box = Gtk.ListBox()
        for i in range(400):
            box.append(Gtk.Label(label=f'Row {i}', xalign=0, margin_top=14, margin_bottom=14, margin_start=20))
        s = Gtk.ScrolledWindow(child=box)
        w.set_child(s)
        w.present()
        a = s.get_vadjustment()
        s.add_tick_callback(lambda _w, clock: (log.append((clock.get_frame_time(), a.get_value())), True)[1])
        GLib.timeout_add_seconds(seconds, app.quit)
    app = Gtk.Application(application_id='dev.vmable.scroll')
    app.connect('activate', activate)
    app.run([])
    open(out, 'w').write('\n'.join(f'{t} {v:.3f}' for t, v in log))


def read(path, finger_ms):
    rows = [tuple(map(float, l.split())) for l in open(path) if ' ' in l]
    steps, gaps, still, used = [], [], 0, 0
    i = 1
    while i < len(rows):
        if rows[i][1] == rows[i - 1][1]:
            i += 1
            continue
        start = rows[i][0]                                      # a swipe begins: look at it while the finger is down
        part = [r for r in rows[i:] if r[0] < start + (finger_ms - 80) * 1000][4:]
        d = [b[1] - a[1] for a, b in zip(part, part[1:])]
        g = [(b[0] - a[0]) / 1000 for a, b in zip(part, part[1:])]
        if len(d) > 20 and abs(sum(d)) > 30:
            m = sum(map(abs, d)) / len(d)
            steps += [abs(x) / m for x in d]
            gaps += g
            still += sum(x == 0 for x in d)
            used += 1
        while i < len(rows) and rows[i][0] < start + 1.9e6:
            i += 1
    if not steps:
        return print('nothing moved')
    n = len(steps)
    dev = (sum((x - 1) ** 2 for x in steps) / n) ** .5
    beat = sorted(gaps)[n // 2]
    print(f'{used} swipes, {n} pictures {beat:.2f} ms apart, {sum(g > beat * 1.5 for g in gaps)} late; '
          f'steps uneven by {dev * 100:.0f} %, {still} pictures without movement')


if sys.argv[1] == '-r':
    read(sys.argv[2], 700)
else:
    show(int(sys.argv[1]), sys.argv[2])
