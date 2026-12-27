#!/bin/bash
# spaces-test.sh: do windows stay on the desktop they are on, whatever their size? In a GNOME without a screen on this PC.
# After scripts/dev/e2e/run.sh desktop, which prepares $VMABLE_TMP/e2e/data. EXT=dir: another copy of the extension.
cd "$(dirname "$(readlink -f "$0")")/../.." || exit
S=${VMABLE_TMP:-/tmp/vmable-dev}; W=$S/e2e; export HOST=pc VMABLE_TMP=$S/spaces; T=$VMABLE_TMP; bad=0
[ -d "$W/bus/usr/bin" ] && export BUS=$W/bus/usr/bin
rm -rf "$T/data"; mkdir -p "$T/data/gnome-shell/extensions"; cp -r "$W/data/gnome-shell/modes" "$T/data/gnome-shell/"
ln -s "${EXT:-$PWD/native/guest/usr/local/share/gnome-shell/extensions/vmable@vmable.dev}" "$T/data/gnome-shell/extensions/vmable@vmable.dev"
cat >"$T/win.py" <<'P'
import sys, gi
gi.require_version("Gtk", "4.0")
from gi.repository import Gtk, GLib
name, how = sys.argv[1:]
def show(app):
    w = Gtk.ApplicationWindow(application=app, title=name, default_width=500, default_height=350)
    if how == "big": w.maximize()
    if how == "late": GLib.timeout_add(150, lambda: w.maximize())
    w.present()
a = Gtk.Application(application_id="org.test." + name); a.connect("activate", show); a.run([])
P
n() { scripts/dev/nest.sh js "$1" 2>&1 | tail -1 | tr -d "\"'"; }
open() { scripts/dev/nest.sh run 60 "python3 $T/win.py $1 $2" >/dev/null 2>&1 & sleep 2.5; }
FIND="const f = t => global.get_window_actors().map(a => a.meta_window).find(w => w.title === t);"
do_() { n "$FIND $1; 1" >/dev/null; sleep 1; }
is() { local g; g=$(n "$FIND ['A','B','C','D'].filter(f).map(t => t + f(t).get_workspace().index()).join(' ') + ' at ' + global.workspace_manager.get_active_workspace_index()"); case $g in *"$2"*) echo "ok   $1: $2";; *) echo "BAD  $1: [$g], not [$2]"; bad=$((bad + 1));; esac; }
scripts/dev/nest.sh stop >/dev/null 2>&1
WITH="XDG_DATA_DIRS=$T/data:/usr/share/ubuntu:/usr/share/gnome:/usr/local/share:/usr/share" scripts/dev/nest.sh start 1600x1000 1 >/dev/null 2>&1
do_ "Main.overview.hide()"
open A small;                       is "a program" "A0 at 0"
open B big;                         is "one that opens maximized" "A0 B0 at 0"
open C late;                        is "one that maximizes itself after opening" "A0 B0 C0 at 0"
do_ "f('A').activate(0); f('A').maximize()"; is "the user maximizes one" "A0 B0 C0 at 0"
open D small;                       is "a program opened on top of it" "A0 B0 C0 D0 at 0"
do_ "f('A').activate(0); f('A').unmaximize()"; is "made smaller" "A0 B0 C0 D0 at 0"
do_ "f('A').make_fullscreen()";     is "the whole screen" "A0 B0 C0 D0 at 0"
do_ "f('D').change_workspace_by_index(1, false)"; is "one the user moves goes" "D1"
echo "$bad wrong"; grep -iE "JS ERROR|expose.js" "$T/nest/shell.log" | head -5
scripts/dev/nest.sh stop >/dev/null 2>&1; exit $((bad > 0))
