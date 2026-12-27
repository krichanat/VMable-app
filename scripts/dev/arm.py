#!/usr/bin/env python3
"""arm.py: Ubuntu under vmrun on the PC, when the tablet is not at hand.

An arm64 Linux in our QEMU (vm/bench) with the official Ubuntu Desktop put where the app puts it, run by the same
libvmrun, as a user who may not make namespaces or change its root. No Android: no screen, sound, GPU or SELinux.

  arm.py make            the disk, from vm/native/iso/*.squashfs unpacked into vm/native/rootfs/u (about 3 minutes): Ubuntu as the
                         app has it when it has unpacked everything and has not run vmable-setup yet
  arm.py start | stop    the machine; what it writes goes into vm/bench/work.qcow2 on top of that disk
  arm.py fresh           the same as start, with the disk as "make" left it (what was written since is gone)
  arm.py run  'command'  in Ubuntu, as its user, through vmrun (like scripts/ush)
  arm.py root 'command'  the same as "root" (VMABLE_ROOT=1)
  arm.py sh   'command'  outside of Ubuntu, as the machine's real root
  arm.py put FILE PATH   copies a file to PATH of the machine
  arm.py vmrun           copies the current native/build/vmrun

A command's own input comes from standard input when it is not a terminal and --in is given first.
"""
import json, os, shutil, socket, stat, struct, subprocess, sys, tarfile, time

R = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
B = f"{R}/vm/bench"
U = "/data/data/com.vmable.dev/files/u"
UID, PORT = 1000, 7777
LEFT_OUT = {"boot", "cdrom", "dev", "proc", "sys", "run", "tmp", "snap", "usr/src", "usr/lib/modules", "usr/lib/firmware", "usr/lib/snapd",
            "var/lib/snapd", "etc/apt/sources.list.d/cdrom.sources"}          # as in UbuntuSetup.kt
ANDROIDS = ["dev/" + d for d in "null zero full random urandom tty ptmx pts fd stdin stdout stderr kgsl-3d0 dma_heap".split()] + ["proc", "sys/devices/system/cpu"]

# Out here the tools are busybox: Ubuntu's own want to be hard links, which only vmrun makes of these symlinks again.
INIT = r"""#!/bin/bash
export PATH=/bb:/usr/sbin:/usr/bin LANG=C.UTF-8
[ -e /bb/ls ] || /usr/bin/busybox --install -s /bb
mount -t proc proc /proc; mount -t sysfs sys /sys; mount -t devtmpfs dev /dev
[ -e /dev/fd ] || ln -s /proc/self/fd /dev/fd; mkdir -p /dev/pts /dev/shm; mount -t devpts -o gid=5,mode=620,ptmxmode=666 pts /dev/pts; mount -t tmpfs -o mode=1777 shm /dev/shm
mount -t tmpfs -o mode=755 run /run; mount -t tmpfs -o mode=1777 tmp /tmp
ln -s /proc/self/fd /dev/fd; ln -s fd/0 /dev/stdin; ln -s fd/1 /dev/stdout; ln -s fd/2 /dev/stderr
chmod 666 /dev/null /dev/zero /dev/full /dev/random /dev/urandom /dev/tty /dev/ptmx
echo 0 >/proc/sys/user/max_user_namespaces
hostname android
ip link set lo up; ip link set eth0 up; ip addr add 10.0.2.15/24 dev eth0; ip route add default via 10.0.2.2
date -s "@$(sed 's/.*now=\([0-9]*\).*/\1/' /proc/cmdline)" >/dev/null
echo "ready"
exec python3 /agent.py
"""
AGENT = r"""
import json, os, signal, socket, struct, subprocess, threading
def serve(c):
    f = c.makefile("rwb")
    q = json.loads(f.readline())
    def user():
        os.setsid()
        if q["uid"]: os.setgroups([3003, 9997]); os.setgid(q["uid"]); os.setuid(q["uid"])
    p = subprocess.Popen(q["cmd"], stdin=subprocess.PIPE if q["input"] else subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                         preexec_fn=user, cwd=q["cwd"], env=q["env"])
    def feed():
        n = q["input"]
        try:
            while n:
                b = f.read(min(n, 1 << 18))
                if not b: break
                p.stdin.write(b); n -= len(b)
            p.stdin.close()
        except OSError: pass
    if q["input"]: threading.Thread(target=feed, daemon=True).start()
    try:
        while True:
            b = os.read(p.stdout.fileno(), 65536)
            if not b: break
            c.sendall(struct.pack(">I", len(b)) + b)
        c.sendall(struct.pack(">Ii", 0, p.wait()))
    except OSError:
        os.killpg(p.pid, signal.SIGKILL)
    c.close()
def reap():
    signal.signal(signal.SIGCHLD, signal.SIG_DFL)
s = socket.create_server(("0.0.0.0", 7777), backlog=32)
while True:
    c, _ = s.accept()
    threading.Thread(target=serve, args=(c,), daemon=True).start()
"""


def target(link, to):
    """Where a link must lead: as UbuntuSetup.target()."""
    if to.startswith("/"):
        return to if to == "/dev/null" or to.startswith("/proc/") else U + to
    if to.split("/").count("..") <= link.count("/"):
        return to
    at = link.split("/")[:-1]
    for p in to.split("/"):
        if p == "..":
            at = at[:-1]
        elif p not in ("", "."):
            at.append(p)
    return U + "/" + "/".join(at)


def make():
    tree = f"{B}/tree"
    root = tree + U
    if not os.path.isdir(root):
        os.makedirs(os.path.dirname(root), exist_ok=True)
        os.rename(f"{R}/vm/native/rootfs/u", root)
    first = {}
    for base, dirs, files in os.walk(root) if not os.path.isdir(f"{root}/.vmable") else ():       # the second time it is all done
        rel = os.path.relpath(base, root)
        rel = "" if rel == "." else rel + "/"
        for d in list(dirs):
            if rel + d in LEFT_OUT and not os.path.islink(f"{base}/{d}"):
                dirs.remove(d)
                subprocess.run(["chmod", "-R", "u+rwX", f"{base}/{d}"], check=True)
                subprocess.run(["rm", "-rf", "--one-file-system", f"{base}/{d}"], check=True)
            elif not os.path.islink(f"{base}/{d}"):
                os.chmod(f"{base}/{d}", stat.S_IMODE(os.lstat(f"{base}/{d}").st_mode) | 0o700)
        for f in files + [d for d in dirs if os.path.islink(f"{base}/{d}")]:
            p, name = f"{base}/{f}", rel + f
            st = os.lstat(p)
            if name in LEFT_OUT:
                os.unlink(p)
            elif stat.S_ISLNK(st.st_mode):
                old = os.readlink(p)
                if not old.startswith(U) and target(name, old) != old:
                    os.unlink(p)
                    os.symlink(target(name, old), p)
            elif st.st_nlink > 1:
                if (one := first.setdefault(st.st_ino, name)) != name:
                    os.unlink(p)
                    os.symlink(f"{U}/./{one}", p)
            if stat.S_ISREG(st.st_mode) and not st.st_mode & 0o600 == 0o600 and os.path.lexists(p) and not os.path.islink(p):
                os.chmod(p, stat.S_IMODE(st.st_mode) | 0o600)
    with tarfile.open(f"{R}/android/app/src/main/assets/native/parts.tar") as t:
        t.extractall(root, filter="fully_trusted")
    for l in ANDROIDS:
        if not os.path.lexists(f"{root}/{l}"):
            os.makedirs(os.path.dirname(f"{root}/{l}"), exist_ok=True)
            os.symlink("/" + l, f"{root}/{l}")
    for d in ("proc", "sys", "dev", "run", "tmp", "root", "mnt", "bb"):
        os.makedirs(f"{tree}/{d}", exist_ok=True)
    for l, to in {"usr": U + "/usr", "etc": U + "/etc", "var": U + "/var", "opt": U + "/opt", "bin": "usr/bin", "sbin": "usr/sbin", "lib": "usr/lib"}.items():
        if not os.path.lexists(f"{tree}/{l}"):
            os.symlink(to, f"{tree}/{l}")
    for name, text in {"init": INIT, "agent.py": AGENT}.items():
        with open(f"{tree}/{name}", "w") as f:
            f.write(text)
        os.chmod(f"{tree}/{name}", 0o755)
    subprocess.run(["cp", f"{R}/native/build/vmrun", f"{tree}{os.path.dirname(U)}/vmrun"], check=True)
    for old in ("disk.img", "work.qcow2"):          # the second only holds what differs from the first
        if os.path.exists(f"{B}/{old}"):
            os.unlink(f"{B}/{old}")
    subprocess.run(["/usr/sbin/mke2fs", "-q", "-t", "ext4", "-O", "^has_journal", "-m", "0", "-E", "lazy_itable_init=1", "-d", tree, f"{B}/disk.img", "24G"], check=True)
    print("made", f"{B}/disk.img")


def ask(cmd, uid=0, cwd="/", env=None, data=None, out=None):
    """Runs a command in the machine; its output goes to out (a file) or is given back. Returns (status, output)."""
    c = socket.create_connection(("127.0.0.1", PORT))
    size = 0 if data is None else os.fstat(data.fileno()).st_size if hasattr(data, "fileno") else len(data)
    c.sendall(json.dumps({"cmd": cmd, "uid": uid, "cwd": cwd, "env": env or {"PATH": "/bb:/usr/sbin:/usr/bin", "LANG": "C.UTF-8", "HOME": "/root"}, "input": size}).encode() + b"\n")
    if size:
        if hasattr(data, "fileno"):
            c.sendfile(data)
        else:
            c.sendall(data)
    f, got = c.makefile("rb"), []
    while True:
        h = f.read(4)
        if len(h) < 4:
            return -1, b"".join(got)
        n = struct.unpack(">I", h)[0]
        if n == 0:
            return struct.unpack(">i", f.read(4))[0], b"".join(got)
        b = f.read(n)
        if out:
            out.write(b)
            out.flush()
        else:
            got.append(b)


def ubuntu(command, root=False, more=()):
    env = ["HOME=/root" if root else "HOME=/home/ubuntu", "USER=ubuntu", "LANG=C.UTF-8", "TERM=xterm-256color", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
           f"XDG_RUNTIME_DIR=/run/user/{UID}", *(["VMABLE_ROOT=1"] if root else []), *more]
    opts = os.environ.get("VMR_OPTS", "").split()
    return [f"{os.path.dirname(U)}/vmrun", "--root", U, "--cwd", "/", *opts, "/usr/bin/env", "-i", *env, "/bin/bash", "-c", command]


def start(fresh=False):
    os.makedirs(B, exist_ok=True)
    base = os.environ.get("ARM_DISK", "disk.img")       # another one that was kept: a name in vm/bench
    work = f"{B}/{os.path.splitext(base)[0]}.qcow2" if base != "disk.img" else f"{B}/work.qcow2"
    if fresh and os.path.exists(work):
        os.unlink(work)
    if not os.path.exists(work):
        subprocess.run(["qemu-img", "create", "-q", "-f", "qcow2", "-b", os.path.basename(base), "-F", "raw", work], check=True)
    if not os.path.exists(f"{B}/vars.fd"):
        shutil.copy(f"{R}/firmware/vmable-vars.fd", f"{B}/vars.fd")
    mem = os.environ.get("MEM", "4G")
    q = [f"{R}/third_party/build-host/qemu/qemu-system-aarch64", "-name", "vmable-bench", "-M", "virt,gic-version=3", "-cpu", "cortex-a76", "-smp", os.environ.get("SMP", "8"), "-m", mem,
         "-accel", "tcg,thread=multi,tb-size=1024", "-drive", f"if=pflash,format=raw,readonly=on,file={R}/firmware/vmable-code.fd",
         "-drive", f"if=pflash,format=raw,file={B}/vars.fd", "-kernel", f"{R}/vm/ubuntu/boot/vmlinuz", "-append", f"console=ttyAMA0 root=/dev/vda rw init=/init mitigations=off panic=-1 now={int(time.time()) + 7 * 3600}",
         "-drive", f"file={work},format=qcow2,if=none,id=d,cache=unsafe,aio=threads,discard=unmap", "-device", "virtio-blk-pci,drive=d",
         "-netdev", f"user,id=n,hostfwd=tcp:127.0.0.1:{PORT}-:7777", "-device", "virtio-net-pci,netdev=n", "-display", "none", "-serial", f"file:{B}/serial.log", "-monitor", "none", "-pidfile", f"{B}/pid"]
    subprocess.Popen(["nice", "-n", "5", *q], stdout=open(f"{B}/qemu.log", "w"), stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL, start_new_session=True)
    t0 = time.time()
    while time.time() - t0 < 100:
        time.sleep(1)
        try:
            if ask(["true"])[0] == 0:
                print(f"up after {time.time() - t0:.0f} s")
                return 0
        except OSError:
            pass
    print("it did not start: see vm/bench/serial.log")
    return 1


def main():
    a = sys.argv[1:]
    data = None
    if a and a[0] == "--in":
        a, data = a[1:], sys.stdin.buffer.read()
    if not a:
        sys.exit(__doc__)
    if a[0] == "make":
        make()
    elif a[0] in ("start", "fresh"):
        sys.exit(start(a[0] == "fresh"))
    elif a[0] == "stop":
        try:
            ask(["/bin/sh", "-c", "sync; mount -o remount,ro / ; sync"])
        except OSError:
            pass
        if os.path.exists(f"{B}/pid"):
            os.kill(int(open(f"{B}/pid").read()), 15)
    elif a[0] in ("run", "root"):
        sys.exit(ask(ubuntu(a[1], a[0] == "root"), UID, data=data, out=sys.stdout.buffer)[0] & 255)
    elif a[0] == "sh":
        sys.exit(ask(["/bin/bash", "-c", a[1]], data=data, out=sys.stdout.buffer)[0] & 255)
    elif a[0] == "put":
        with open(a[1], "rb") as f:
            mode = stat.S_IMODE(os.fstat(f.fileno()).st_mode)
            sys.exit(ask(["/bin/sh", "-c", 'cat >"$0.new" && chmod "$1" "$0.new" && mv "$0.new" "$0"', a[2], f"{mode:o}"], UID if a[2].startswith(U) else 0, data=f, out=sys.stdout.buffer)[0])
    elif a[0] == "vmrun":
        with open(f"{R}/native/build/vmrun", "rb") as f:
            sys.exit(ask(["/bin/sh", "-c", 'cat >"$0.new" && chmod 755 "$0.new" && mv "$0.new" "$0"', os.path.dirname(U) + "/vmrun"], data=f)[0])
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
