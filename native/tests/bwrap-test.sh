#!/bin/bash
# The same questions to a bwrap, one after the other. Run it with the real one on a PC and with ours in the native Ubuntu,
# and compare what they print:   BWRAP=bwrap native/tests/bwrap-test.sh
B=${BWRAP:-bwrap}
export LC_ALL=C.UTF-8
W=$(mktemp -d /tmp/bwt.XXXXXX) && cd "$W" || exit
BASE=(--ro-bind /usr /usr --symlink usr/bin /bin --symlink usr/lib /lib --symlink usr/lib64 /lib64 --proc /proc --dev /dev)
clean() { sed -e "s,$W,W,g" -e 's/bwt\.[A-Za-z0-9]*/bwt/g' -e 's/^[^ ]*: line [0-9]*: /sh: /' -e 's/^\/bin\/bash: /sh: /' -e 's/line [0-9]*: //'; }
t() { # name options... -- 'commands'
    local name=$1 r; shift
    local o=(); while [ "$1" != -- ]; do o+=("$1"); shift; done; shift
    echo "== $name"
    "$B" "${BASE[@]}" "${o[@]}" -- /bin/bash -c "$1" 2>&1 </dev/null | clean
    r=${PIPESTATUS[0]}; [ "$r" = 0 ] || echo "exit code $r"
}
raw() { echo "== $1"; shift; "$B" "$@" 2>&1 </dev/null | clean; echo "exit code ${PIPESTATUS[0]}"; }

mkdir -p a/sub b ro; echo A >a/file; echo B >b/file; echo R >ro/file; ln -s /etc/passwd a/abs; ln -s ../b/file a/rel; ln -s sub a/dirlink; ln -s file a/link; ln ro/file ro/hard

t root -- 'ls / | grep -v "^opt$"; ls /dev | grep -v console; readlink /lib /dev/fd /dev/ptmx'
t read-only -- 'echo x >/usr/x; mkdir /usr/x; mkdir /usr/bin; rm /usr/bin/true; rmdir /usr/lib; touch /usr/bin/true; chmod 755 /usr/bin; ln -s x /usr/x; ln /usr/bin/true /usr/x; mv /usr/bin/true /usr/x; echo x >/usr/none/x; echo x >/usr/bin/true; cat /usr/none; truncate -s 0 /usr/bin/true; [ -w /usr ] || echo not writable; [ -w /usr/bin/true ] || echo nor that; [ -w /dev/null ] && echo but that; cd /usr/bin; echo x >x; rm true; touch true; mkdir x; mkdir ../bin'
t read-only-file --ro-bind "$W/ro/file" /f --ro-bind "$W/ro" /ro -- 'cat /f /ro/hard; echo x >/f; echo x >>/f; rm /f; mv /f /g; cp /usr/bin/true /f; rm -f /ro/file; sed -i s/R/r/ /ro/file; cat /ro/file; ls /ro'
t bind --bind "$W/a" /x -- 'cat /x/file /x/link; echo new >/x/new; mkdir /x/d; mv /x/new /x/d/n; cat /x/d/n; rm -r /x/d; echo more >>/x/file; ls /x; cat /x/abs; cat /x/rel; ls -d /x/dirlink/..; cd /x/dirlink; pwd; pwd -P; ls ..; cd ../..; pwd -P; ls -ld /x | cut -c1-10'
cat a/file; ls a
t bind-file --bind "$W/a/file" /etc/one --bind "$W/b" /b -- 'echo again >>/etc/one; cat /etc/one; rm /etc/one; mv /etc/one /etc/two; rmdir /b; mv /b /c; rm -r /etc; ls /etc; rm -rf /b; ls /b; mkdir /b; mkdir -p /b/x/y; ls -R /b'
cat a/file; echo B >b/file
t tmpfs --tmpfs /t --perms 1777 --tmpfs /s --perms 0700 --tmpfs /u/v/w -- 'echo x >/t/x; mv /t/x /t/y; cat /t/y; stat -c "%a %n" /t /s /u /u/v /u/v/w; ln /t/y /t/z; cat /t/z; rm /t/y; cat /t/z; ls /t'
t over --bind "$W/a" /x --tmpfs /x/sub --bind "$W/b" /x/sub/deep --ro-bind "$W/ro" /x/sub/deep/ro -- 'echo 1 >/x/sub/one; ls /x /x/sub /x/sub/deep /x/sub/deep/ro; cat /x/dirlink/deep/file; cd /x/sub/deep/ro; pwd -P; cat ../file; cat ../../one; echo x >y; echo z >../z'
ls a/sub b; rm -rf b/z b/ro
t hides --bind "$W/a" /x/y --tmpfs /x -- 'ls -A /x; ls /x/y'
t replaces --bind "$W/a" /x --bind "$W/b" /x -- 'cat /x/file'
t whole --ro-bind / / --dev /dev --proc /proc --tmpfs /tmp --bind "$W/a" "$W/a" -- "ls /tmp/bwt*; cat $W/a/file; cat $W/b/file; echo x >/etc/x; echo x >$W/a/x; ls $W/a; rm $W/a/x"
t made --dir /d --perms 0750 --dir /e --file 3 /m/f --perms 0600 --file 4 /n/g --bind-data 5 /p --ro-bind-data 6 /q --perms 0644 --ro-bind-data 7 /etc/q --chmod 0711 /d -- 'stat -c "%a %n" /d /e /m /m/f /n /n/g /p /q /etc/q; cat /m/f /n/g /p /q /etc/q; echo x >>/p; cat /p; echo x >>/q; echo x >>/m/f; cat /m/f' 3< <(echo three) 4< <(echo four) 5< <(echo five) 6< <(echo six) 7< <(echo seven)
raw fds-needed --file 3 /f true
t links --symlink /usr/bin/true /l/abs --symlink ../usr/bin/env /l/rel --symlink usr/bin /bin -- 'readlink /l/abs /l/rel; /l/abs && echo ran; /l/rel echo ran; ln -s /usr/bin/true /l/mine; readlink /l/mine; readlink -f /l/mine /l/rel /bin/sh; ls -l /l | wc -l'
raw link-exists "${BASE[@]}" --symlink usr/other /bin true
raw link-on-file "${BASE[@]}" --symlink x /usr true
raw no-source --bind /none /x true
raw no-source-try "${BASE[@]}" --bind-try /none /x --ro-bind-try /none2 /y -- /bin/sh -c 'ls -d /x /y'
raw no-program "${BASE[@]}" /none
raw no-program-2 "${BASE[@]}" none
raw unknown --what
raw nothing --ro-bind / /
raw arguments --bind /usr
raw bad-fd --file x /y true
raw bad-mode --perms 9 --dir /x true
raw twice --perms 700 --perms 700 --dir /x true
raw remount-none "${BASE[@]}" --remount-ro /none true
raw parent-ro "${BASE[@]}" --dir /usr/none/x true
t exit -- 'exit 7'
t killed -- 'kill -9 $$'
t argv0 --argv0 me -- 'echo $0'
echo "== environment"; A=1 HOME=/none "$B" "${BASE[@]}" --clearenv --setenv X 1 --setenv Y 'a b' --unsetenv X --chdir /usr env | sort
echo "== directory"; for d in "$W/a" /usr/lib /none; do (cd $d 2>/dev/null; HOME=/usr/share "$B" "${BASE[@]}" --bind "$W/a" "$W/a" -- /bin/sh -c 'pwd; pwd -P; echo $PWD') | clean; done
echo "== elsewhere"; HOME=/usr/share "$B" "${BASE[@]}" -- /bin/sh -c 'pwd -P; echo $PWD'; "$B" "${BASE[@]}" --chdir /none true; echo $?
echo "== status"; "$B" "${BASE[@]}" --json-status-fd 3 -- /bin/sh -c 'exit 3' 3>st; sed 's/: [0-9]*[,0-9a-z": -]*}/: N }/' st | sed '1s/.*child-pid.*/child-pid/'
echo "== status, not started"; "$B" "${BASE[@]}" --json-status-fd 3 -- /none 3>st 2>/dev/null; wc -l <st
echo "== info"; "$B" "${BASE[@]}" --unshare-pid --info-fd 3 -- /bin/true 3>st; python3 -c 'import json; print(json.load(open("st"))["child-pid"] > 1)'
echo "== remount"; "$B" "${BASE[@]}" --remount-ro / --tmpfs /t -- /bin/sh -c 'echo x >/x; echo y >/t/y; mkdir /d; ls /t' 2>&1 | clean
echo "== args"; "$B" --args 3 --setenv Z 3 /bin/sh -c 'echo $Z $Q; ls /usr/bin/true' 3< <(printf '%s\0' "${BASE[@]}" --setenv Q 'a  b')
echo "== block"; mkfifo go; "$B" "${BASE[@]}" --block-fd 3 -- /bin/echo started 3<>go & sleep .5; echo waited; echo >go; wait $!
echo "== all go with the first"; "$B" "${BASE[@]}" --unshare-pid --die-with-parent -- /bin/bash -c 'sleep 300.25 & sleep 300.5' & p=$!; sleep .6; kill -9 $p; sleep .6; pgrep -fc '^(/bin/|)sleep 300\.'
echo "== the rest goes on"; mkfifo sync; (cat sync; echo closed) & c=$!; "$B" "${BASE[@]}" --unshare-pid --bind "$W/a" /x --sync-fd 9 -- /bin/bash -c '(sleep 1; echo later >/x/later) >/dev/null 2>&1 & exit 4' 9>sync; echo "code $?"; ls a | grep later; wait $c; cat a/later; rm a/later
echo "== self"; "$B" "${BASE[@]}" --bind "$W/a" /x --file 3 /made -- /usr/bin/python3 -c '
import os, socket, stat
f = open("/x/file"); g = open("/made"); d = os.open("/x/sub", os.O_RDONLY)
print(os.readlink("/proc/self/exe"), os.readlink(f"/proc/self/fd/{f.fileno()}"), os.readlink(f"/proc/self/fd/{g.fileno()}"), os.readlink(f"/proc/self/fd/{d}"))
os.chdir("/x/sub"); print(os.getcwd(), os.readlink("/proc/self/cwd"), os.readlink("/proc/self/root"))
os.fchdir(os.open("/usr/share", os.O_RDONLY)); print(os.getcwd())
s = socket.socket(socket.AF_UNIX); s.bind("/x/sock"); s.listen(); c = socket.socket(socket.AF_UNIX); c.connect("../../x/sock"); print(c.getpeername(), s.getsockname())
os.unlink("/x/sock")
print(sorted(os.listdir(d)), os.stat("made", dir_fd=os.open("/", os.O_RDONLY)).st_size, open("/proc/self/root/made").read().strip())
e = os.open("/usr", os.O_RDONLY)
for what in (lambda: os.open("new", os.O_CREAT | os.O_WRONLY, dir_fd=e), lambda: os.mkdir("bin", dir_fd=e), lambda: os.mkdir("new", dir_fd=e), lambda: os.unlink("bin/true", dir_fd=e),
             lambda: os.rename("/x/file", "/usr/file"), lambda: os.rename("/usr/bin/true", "/x/true"), lambda: os.utime("bin/true", dir_fd=e), lambda: os.open("bin/true", os.O_CREAT | os.O_EXCL, dir_fd=e),
             lambda: os.setxattr("/usr/bin/true", "user.x", b""), lambda: os.access("bin", os.W_OK, dir_fd=e), lambda: os.open("bin/true", os.O_CREAT, dir_fd=e) > 2):
    try: print(what())
    except OSError as x: print(x.strerror)
' 3< <(echo made) 2>&1 | clean
echo "== seen from outside"; "$B" "${BASE[@]}" --unshare-pid --ro-bind-data 3 /.flatpak-info -- /bin/bash -c 'exec sleep 3.75' 3< <(echo "[Application]") & sleep .7; p=$(pgrep -fx 'sleep 3.75' | head -1); cat /proc/$p/root/.flatpak-info; ls /proc/$p/root/usr | grep -c bin; wait
echo "== filter"; python3 - >filter <<'P'
import platform, struct
arm = platform.machine() == "aarch64"
nr = 34 if arm else 83                          # mkdirat, mkdir
import sys
prog = [(0x20, 0, 0, 0), (0x15, 0, 1, nr), (0x06, 0, 0, 0x00050000 | 1), (0x06, 0, 0, 0x7fff0000)]
sys.stdout.buffer.write(b"".join(struct.pack("HBBI", *p) for p in prog))
P
"$B" "${BASE[@]}" --tmpfs /t --seccomp 3 -- /usr/bin/python3 -c '
import os
try: os.mkdir("/t/x")
except OSError as x: print(x.strerror)
print(open("/proc/self/status").read().split("Seccomp:")[1].split()[0])' 3<filter
echo "== nested"; "$B" "${BASE[@]}" --unshare-user --disable-userns -- /usr/bin/bwrap --ro-bind / / true 2>&1 | cut -c1-48
echo "== left"; ls -A /run/vmable/box 2>/dev/null | grep -v '^\.lock$'
cd /; rm -rf "$W"
