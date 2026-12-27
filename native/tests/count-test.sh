#!/bin/bash
# Large files with several names: vmrun keeps them in /.vmable/links and must delete them with the last name. Runs inside Ubuntu.
L=/.vmable/links bad=0
cd "$(mktemp -d /tmp/count.XXXXXX)" || exit; mkdir -p $L; before=$(ls $L | sort)
new() { ls $L | sort | comm -13 <(echo "$before") - | grep -vc '\.n$'; }
is() { local got; got=$(new); if [ "$got" = "$2" ] && [ "$(ls $L | sort | comm -13 <(echo "$before") - | grep -c '\.n$')" = "${3:-$2}" ]; then echo "ok   $1"; else echo "BAD  $1: $got left, not $2"; bad=$((bad + 1)); fi; }
big() { head -c 2000000 /dev/urandom >"$1"; }
big a; ln a b; is "two names" 1; cmp a b; rm a; is "one of them gone" 1; [ "$(stat -c %s b)" = 2000000 ] || echo BAD size; rm b; is "both gone" 0
big a; ln a b; ln b c; echo x >new; mv -f new b; is "one replaced" 1; [ "$(cat b)" = x ] || echo BAD content; rm a; is "one more gone" 1; rm c; is "all gone" 0; rm b
big a; ln a b; python3 -c 'import os; os.rename("a", "a")'; is "renamed to itself" 1; mv a z; is "moved" 1; rm z b; is "gone after a move" 0
big f; big f.dpkg-new; ln f f.dpkg-tmp; mv f.dpkg-new f; is "dpkg: replaced" 1; rm f.dpkg-tmp; is "dpkg: done" 0; rm f
mkdir d; big d/0; for i in $(seq 1 60); do ln d/0 d/$i; done; is "61 names" 1; rm -r d; is "directory gone" 0
big a; big b; ln a a2; ln b b2; is "two files" 2; python3 -c 'import ctypes; l = ctypes.CDLL(None, use_errno=True); assert l.renameat2(-100, b"a", -100, b"b", 2) == 0'; is "traded places" 2; rm a a2 b b2; is "all gone again" 0
big a; ln a b; rm $L/*.n 2>/dev/null; rm a b; is "one without a count stays" 1 0; ls $L | sort | comm -13 <(echo "$before") - | while read -r x; do rm "$L/$x"; done
head -c 100000 /dev/urandom >m; ln m m2; is "one of 100 KB" 1; echo x >>m2; cmp m m2 || echo BAD content; rm m m2; is "both gone" 0
python3 - <<'P' || bad=$((bad + 1))
import os
def count(name, want, what):
    n = os.stat(name).st_nlink, os.lstat(name).st_nlink
    print("ok  " if n == (want, want) else "BAD ", "links:", what, n); assert n == (want, want)
for size in 10, 200000:
    open("t", "wb").write(b"x" * size); count("t", 1, "alone")
    os.link("t", "tx"); count("t", 2, "with another name"); count("tx", 2, "by that name"); os.unlink("tx"); count("t", 1, "alone again")
    os.link("t", "lock"); count("t", 2, "as a lock"); os.link("t", "u"); count("t", 3, "three names")
    open("n", "w").close(); os.rename("n", "u"); count("t", 2, "one replaced"); os.unlink("t"); count("lock", 1, "the first name gone")
    os.unlink("lock"); os.unlink("u")
P
mkdir -m 700 g; timeout 30 gpg --homedir g --batch -q --passphrase "" --quick-gen-key me@example.org ed25519 sign never 2>/dev/null; gpg --homedir g -k 2>/dev/null | grep -q me@example.org && echo "ok   gpg makes a key" || { echo "BAD  gpg"; bad=$((bad + 1)); }; gpgconf --homedir g --kill all; is "gpg" 0
python3 - <<'P' || bad=$((bad + 1))
import errno, os, socket, struct, tempfile
try: os.open(".", os.O_TMPFILE | os.O_RDWR); print("BAD  O_TMPFILE")
except OSError as e: print("ok  " if e.errno == errno.EOPNOTSUPP else "BAD ", "O_TMPFILE:", e.strerror)
with tempfile.TemporaryFile() as f: f.write(b"x"); print("ok   temporary file")
fd = os.open(".", os.O_TMPFILE | os.O_EXCL | os.O_RDWR); print("ok   O_TMPFILE | O_EXCL")
s = socket.socket(socket.AF_UNIX); s.bind("s"); s.listen()
for who, env in ("root", {"VMABLE_ROOT": "1"}), ("user", {}):
    pid = os.spawnvpe(os.P_NOWAIT, "python3", ["python3", "-c", """
import os, socket, struct, sys, time
c = socket.socket(socket.AF_UNIX); c.connect("s")
c.sendmsg([b"hello"], [(socket.SOL_SOCKET, 2, struct.pack("iII", os.getpid(), os.getuid(), os.getgid()))]); c.recv(1)"""], os.environ | env)
    c, _ = s.accept(); data = c.recv(9); peer = struct.unpack("iII", c.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12)); c.send(b"x")
    want = 0 if who == "root" else os.getuid()
    print("ok  " if data == b"hello" and peer == (pid, want, 0 if who == "root" else os.getgid()) and os.waitpid(pid, 0)[1] == 0 else "BAD ", who, "at the other end:", peer[1:])
P
rm -rf "$PWD"; echo "$bad wrong"
