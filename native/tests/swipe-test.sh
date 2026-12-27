#!/bin/bash
# swipe-test.sh: how evenly does the picture move with three fingers on a touchpad, and after them? In a GNOME without a screen on this PC.
# After scripts/dev/e2e/run.sh desktop, which prepares $VMABLE_TMP/e2e/data. OFF=1: without glide.js, for comparison.
cd "$(dirname "$(readlink -f "$0")")/../.." || exit
S=${VMABLE_TMP:-/tmp/vmable-dev}; W=$S/e2e; export HOST=pc VMABLE_TMP=$S/swipe$OFF; T=$VMABLE_TMP
[ -d "$W/bus/usr/bin" ] && export BUS=$W/bus/usr/bin
rm -rf "$T/data"; mkdir -p "$T/data/gnome-shell/extensions"; cp -r "$W/data/gnome-shell/modes" "$T/data/gnome-shell/"
cp -r native/guest/usr/local/share/gnome-shell/extensions/vmable@vmable.dev "$T/data/gnome-shell/extensions/"
[ -n "$OFF" ] && sed -i '/_glide = new Glide/d; /_glide.destroy/d' "$T/data/gnome-shell/extensions/vmable@vmable.dev/extension.js"
n() { scripts/dev/nest.sh js "$1" 2>&1 | tail -1; }
scripts/dev/nest.sh stop >/dev/null 2>&1
WITH="XDG_DATA_DIRS=$T/data:/usr/share/ubuntu:/usr/share/gnome:/usr/local/share:/usr/share" scripts/dev/nest.sh start 1600x1000 1 >/dev/null 2>&1
n "Main.overview.hide(); global.workspace_manager.append_new_workspace(false, 0); 1" >/dev/null; sleep 1
# The touchpad's own signals, a reading every 8 ms, with a tremble of +-4 units (0.4 mm), 12 times a second: SPEED in units/ms (400 are a desktop's width)
cat >"$T/play.js" <<'J'
globalThis.R = {log: [], done: false};
globalThis.swipe = (tracker, read, speed, ms, tremble, active) => {
    const {GLib} = imports.gi, now = () => GLib.get_monotonic_time() / 1000, g = tracker._touchpadGesture, t0 = now(); let last = 0, up = false;
    R.log = []; R.done = false;
    const seen = global.stage.connect('after-paint', () => { const x = read(); if (x !== null) R.log.push([Math.round(now() - t0), +x.toFixed(4), up ? 1 : 0]); });
    g.emit('begin', t0, 800, 500);
    GLib.timeout_add(0, 8, () => {
        const t = now() - t0, at = speed * Math.min(t, ms) + tremble * Math.sin(2 * Math.PI * 12 * t / 1000);
        if (t < ms) { g.emit('update', now(), at - last, 400); last = at; return true; }
        g.emit('end', now(), 400); up = true;
        GLib.timeout_add(0, 1200, () => { global.stage.disconnect(seen); R.done = true; return false; });
        return false;
    });
};
globalThis.A = Main.wm._workspaceAnimation; globalThis.C = Main.overview._overview.controls; 1
J
n "$(cat "$T/play.js")" >/dev/null
try() { n "$2; 1" >/dev/null; sleep $(($3)); n "JSON.stringify(R.log) + '#' + ($4)" >"$T/$1.txt"; }
WS="A._swipeTracker, () => A._switchData?.monitors[0]?.progress ?? null"; OV="Main.overview._swipeTracker, () => C._stateAdjustment.value"
IS="global.workspace_manager.get_active_workspace_index()"
try sideways "swipe($WS, 0.9, 250, 4)" 2 "$IS"
try back "swipe($WS, -0.9, 250, 4)" 2 "$IS"
try little "swipe($WS, 0.1, 600, 4)" 2 "$IS"
try overview "swipe($OV, 0.7, 250, 4)" 2 "C._stateAdjustment.value"
try closed "swipe($OV, -0.7, 250, 4)" 2 "C._stateAdjustment.value + (Main.overview.visible ? ' open' : ' closed')"
n "swipe($WS, 0.9, 200, 0); 1" >/dev/null; sleep .45; try again "swipe($WS, -0.9, 200, 0)" 2 "$IS"      # taken again on its way
python3 - "$T" <<'P'
import json, re, sys
want = dict(sideways='1', back='0', little='0', overview='1', closed='0 closed', again='0'); bad = 0
for name, w in want.items():
    s = open(f"{sys.argv[1]}/{name}.txt").read(); m = re.search(r'(\[\[.*?\]\])#([^"\\\']*)', s.replace('\\', ''))
    if not m: print("BAD ", name, s[:300]); bad += 1; continue
    log, end = json.loads(m[1]), m[2]
    drag = [x for _, x, up in log if not up]; after = [(t, x) for t, x, up in log if up]
    d = [b - a for a, b in zip(drag, drag[1:])]; main = 1 if sum(d) >= 0 else -1
    turns = sum(1 for v in d if v * main < -1e-4)
    steps = [abs(b[1] - a[1]) for a, b in zip(after, after[1:])]; moving = [t for (t, x), s_ in zip(after[1:], steps) if s_ > 1e-4]
    jump = max([abs(after[0][1] - drag[-1])] + steps) if after and drag else 0
    fine = [b - a for a, b in zip(d[5:], d[6:])]; rough = 100 * sum(map(abs, fine)) / max(1, len(fine))
    ok = end == w; bad += not ok
    print("ok  " if ok else "BAD ", f"{name}: ends at {end}; with the fingers {len(drag)} pictures, unevenness {rough:.2f}; after them {(moving[-1] - after[0][0]) if moving else 0} ms, largest step {jump:.3f}")
sys.exit(bad)
P
s=$?; grep -iE "JS ERROR|glide.js" "$T/nest/shell.log" | head -5
scripts/dev/nest.sh stop >/dev/null 2>&1; exit $s
