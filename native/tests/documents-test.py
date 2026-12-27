#!/usr/bin/env python3
"""Do the files that the user chooses reach a sandboxed program, and what it does to them the files? (native/documents, vmrun's links to
documents.) Runs inside Ubuntu, with a session bus of its own: documents-test.py [vmable-documents]"""
import os, shutil, subprocess, sys, tempfile, time

W = tempfile.mkdtemp(prefix="doc.", dir="/tmp")
HOME, RUN, APP = W + "/home", W + "/run", "org.test.App"
PROGRAM = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else "/usr/local/lib/vmable/vmable-documents"
for d in (HOME, RUN, W + "/share/dbus-1/services", HOME + "/Pictures/deep"): os.makedirs(d, 0o700)
open(W + "/share/dbus-1/services/org.freedesktop.portal.Documents.service", "w").write(
    f"[D-BUS Service]\nName=org.freedesktop.portal.Documents\nExec={PROGRAM}\n")
os.environ.update(HOME=HOME, XDG_RUNTIME_DIR=RUN, XDG_DATA_DIRS=W + "/share:/usr/share", DBUS_SESSION_BUS_ADDRESS="unix:path=" + RUN + "/bus", LC_ALL="C.UTF-8")
for v in ("XDG_DATA_HOME", "FLATPAK_USER_DIR"): os.environ.pop(v, None)
daemon = subprocess.Popen(["dbus-daemon", "--nofork", "--nopidfile", "--session", "--address=" + os.environ["DBUS_SESSION_BUS_ADDRESS"]], stderr=open(W + "/bus.log", "w"))
while not os.path.exists(RUN + "/bus"): time.sleep(0.05)
from gi.repository import Gio, GLib

bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
def call(iface, method, args, fds=()):
    r, _ = bus.call_with_unix_fd_list_sync("org.freedesktop.portal.Documents", "/org/freedesktop/portal/documents", "org.freedesktop.portal." + iface,
                                           method, args, None, 0, 20000, Gio.UnixFDList.new_from_array(list(fds)), None)
    return r.unpack()
def text(b): return bytes(b).rstrip(b"\0").decode()

bad = 0
def ok(what, got, want):
    global bad
    good = got == want
    bad += not good
    print("ok  " if good else "BAD ", what, "" if good else f": {got!r}, not {want!r}", flush=True)
def fails(f):
    try: f(); return "no error"
    except (OSError, GLib.Error) as e: return type(e).__name__
def read(p):
    try: return open(p).read()
    except OSError as e: return e.strerror

def add(path, app=APP, flags=1 | 2, rights=("read", "write", "grant-permissions")):   # 1: again for the same file, 2: also next time, 8: directory
    fd = os.open(path, os.O_PATH)
    return call("Documents", "AddFull", GLib.Variant("(ahusas)", ([0], flags, app, list(rights))), [os.dup(fd)])[0][0]
def add_named(folder, name, app=APP):
    return call("Documents", "AddNamedFull", GLib.Variant("(hayusas)", (0, name.encode() + b"\0", 3, app, ["read", "write"])), [os.open(folder, os.O_PATH)])[0]

BOX = ["bwrap", "--ro-bind", "/usr", "/usr", "--symlink", "usr/bin", "/bin", "--symlink", "usr/lib", "/lib", "--proc", "/proc", "--dev", "/dev", "--dir", "/tmp"]
def inside(command, app=APP):
    r = subprocess.run([*BOX, "--bind", f"{RUN}/doc/by-app/{app}", "/run/flatpak/doc", "--chdir", "/run/flatpak/doc", "--", "/bin/bash", "-c", command],
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    return r.stdout.strip()

mount = text(call("Documents", "GetMountPoint", None)[0])
ok("where they are", mount, RUN + "/doc")

letter = HOME + "/letter with spaces ก.txt"; name = os.path.basename(letter)
open(letter, "w").write("one\n"); os.chmod(letter, 0o640)
d = add(letter)
ok("the same file has the same document", add(letter), d)
ok("read", inside(f'cat {d}/*'), "one")
ok("its place cannot be seen", inside(f'ls "{HOME}" 2>&1 | grep -c "No such"'), "1")
ok("a file, not a link", inside(f'stat -c "%F %a %s" {d}/*; [ -L {d}/* ] || echo no link; readlink {d}/*; find {d} -type f | wc -l; ls {d}'), f"regular file 640 4\nno link\n1\n{name}")
ok("added to", (inside(f'echo two >>{d}/*'), read(letter)), ("", "one\ntwo\n"))
ok("written anew", (inside(f'cd {d}; echo three >"{name}"'), read(letter)), ("", "three\n"))
ok("sed -i, which makes a new file and renames it", (inside(f'cd {d}; sed -i s/three/four/ "{name}"; ls | wc -l'), read(letter)), ("1", "four\n"))
ok("GLib does the same with a backup", (inside(f'''cd {d}; python3 -c 'if 1:
    from gi.repository import Gio
    f = Gio.File.new_for_path("{name}"); f.replace_contents(b"five\\n", None, True, 0, None); print(f.load_contents()[1])' '''), read(letter)), ("b'five\\n'", "five\n"))
ok("renamed away and made anew, as editors do", (inside(f'cd {d}; mv "{name}" old; ls; echo six >"{name}"; cat old "{name}"'), read(letter)), (f"{name}\n{name}~\nold\nfive\nsix", "six\n"))
ok("only what was given: no hard link", inside(f'cd {d}; ln "{name}" x 2>&1 | grep -c denied; ls'), f"1\n{name}\n{name}~\nold")
ok("deleted", (inside(f'cd {d}; rm "{name}"; cat "{name}" 2>&1 | grep -c "No such"; [ -e "{name}" ] || echo gone'), os.path.exists(letter)), ("1\ngone", False))
ok("and there again", (inside(f'cd {d}; echo seven >"{name}"; cat *.txt'), read(letter)), ("seven", "seven\n"))

big = HOME + "/big"; open(big, "wb").write(os.urandom(300000)); os.link(big, HOME + "/other")
b = add(big)
ok("one with two names", inside(f"stat -c '%F %s' {b}/big"), "regular file 300000")
ok("replaced: the other name keeps the old one", (inside(f"cd {b}; echo new >tmp; mv tmp big; cat big"), read(big), os.path.getsize(HOME + "/other")), ("new", "new\n", 300000))

s = add_named(HOME, "new file.txt")
ok("Save as: not there yet", (inside(f'ls {s}; cat {s}/* 2>&1 | grep -c "No such"; stat {s}/* 2>&1 | grep -c "No such"'), os.path.exists(HOME + "/new file.txt")), ("new file.txt\n1\n1", False))
ok("Save as: made, and only once", (inside(f'''cd {s}; python3 -c 'if 1:
    import os
    for i in range(2):
        try: os.write(os.open("new file.txt", os.O_WRONLY | os.O_CREAT | os.O_EXCL), b"x"); print("made")
        except OSError as e: print(e.strerror)' '''), read(HOME + "/new file.txt")), ("made\nFile exists", "x"))
s2 = add_named(HOME, "gtk.txt")
ok("Save as with GLib", (inside(f'''python3 -c 'if 1:
    from gi.repository import Gio
    Gio.File.new_for_path("{s2}/gtk.txt").replace_contents(b"y", None, False, 0, None)' '''), read(HOME + "/gtk.txt")), ("", "y"))

open(HOME + "/Pictures/a.png", "w").write("A"); open(HOME + "/Pictures/deep/b.png", "w").write("B"); os.symlink(letter, HOME + "/Pictures/out")
p = add(HOME + "/Pictures", flags=1 | 2 | 8)
ok("where one is in a directory", inside(f'cd {p}/Pictures/deep; /bin/pwd; cat ../a.png; cd ..; /bin/pwd; ls ..; readlink -f deep/b.png; python3 -c "import os; print(os.readlink(\'/proc/self/cwd\'))"'),
   f"/run/flatpak/doc/{p}/Pictures/deep\nA/run/flatpak/doc/{p}/Pictures\nPictures\n/run/flatpak/doc/{p}/Pictures/deep/b.png\n/run/flatpak/doc/{p}/Pictures")
ok("a directory", inside(f'cd {p}/Pictures; ls; cat a.png deep/b.png; echo; stat -c %F .; cat out 2>&1 | grep -c "No such"'), "a.png\ndeep\nout\nAB\ndirectory\n1")
ok("a directory, by its kind", inside(f'find {p} -maxdepth 2 -type d | wc -l; python3 -c "import os; print([(e.name, e.is_dir()) for e in os.scandir(\'{p}\')])"'), "3\n[('Pictures', True)]")
ok("something new in it", (inside(f'cd {p}/Pictures; mkdir more; echo C >more/c; mv a.png more/; rm deep/b.png; ls ..'), sorted(os.listdir(HOME + "/Pictures/more")), os.listdir(HOME + "/Pictures/deep")), ("Pictures", ["a.png", "c"], []))

ok("another program sees nothing", (call("Documents", "GrantPermissions", GLib.Variant("(ssas)", (d, "org.test.Other", ["read"]))), inside("ls; ls * | wc -l", "org.test.Other")), ((), f"{d}\n1"))
call("Documents", "RevokePermissions", GLib.Variant("(ssas)", (d, "org.test.Other", ["read"])))
ok("taken away again", inside("ls", "org.test.Other"), "")
ok("asked for a file", (text(call("Documents", "Info", GLib.Variant("(s)", (d,)))[0]), call("Documents", "Lookup", GLib.Variant("(ay)", (letter.encode() + b"\0",)))[0]), (letter, d))

# On the host they are links: whoever cleans up there does not reach the files.
host = f"{mount}/{p}/Pictures"
ok("on the host a link", (os.path.islink(host), sorted(os.listdir(host))), (True, ["deep", "more", "out"]))
shutil.rmtree(f"{mount}/{p}")
ok("rm -r on the host leaves the files", sorted(os.listdir(HOME + "/Pictures")), ["deep", "more", "out"])

t = add(letter, flags=0)     # a new one, only for now
ok("a second document for the same file", (t != d, inside(f"cat {t}/*")), (True, "seven"))
time.sleep(0.5)      # the permission store writes late
pid = bus.call_sync("org.freedesktop.DBus", "/", "org.freedesktop.DBus", "GetConnectionUnixProcessID", GLib.Variant("(s)", ("org.freedesktop.portal.Documents",)), None, 0, 5000, None).unpack()[0]
os.kill(pid, 15)
while os.path.exists(f"/proc/{pid}"): time.sleep(0.05)
call("Documents", "GetMountPoint", None)
ok("after a restart", (inside(f"cat {d}/*.txt"), inside(f"ls {p}/Pictures | wc -l"), os.path.exists(f"{mount}/{t}"), os.path.exists(f"{mount}/by-app/{APP}/{t}"), read(letter)), ("seven", "3", False, False, "seven\n"))
call("Documents", "Delete", GLib.Variant("(s)", (d,)))
ok("deleted: the file stays", (os.path.exists(f"{mount}/{d}"), os.path.exists(f"{mount}/by-app/{APP}/{d}"), read(letter)), (False, False, "seven\n"))

key = call("FileTransfer", "StartTransfer", GLib.Variant("(a{sv})", ({},)))[0]
call("FileTransfer", "AddFiles", GLib.Variant("(saha{sv})", (key, [0], {})), [os.open(letter, os.O_PATH)])
ok("dragged from one program to another", call("FileTransfer", "RetrieveFiles", GLib.Variant("(sa{sv})", (key, {})))[0], [letter])

ok("a program without documents can start", inside("ls; echo here", "org.test.New"), "here")
print(bad, "wrong"); daemon.terminate(); print(open(W + "/bus.log").read()[-600:] if bad else "", end="")
shutil.rmtree(W, ignore_errors=True)
sys.exit(bad > 0)
