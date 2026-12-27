#!/usr/bin/env python3
"""Pack an extracted Ubuntu arm64 rootfs as a tar stream that works under vmrun.

usage: native-rootfs.py ROOTFS --uid N [--root HOSTDIR] > rootfs.tar
(HOSTDIR must be the real path: /data/user/0 is a symlink to /data/data)

An Android app cannot make hard links, device nodes or files owned by others, and has no chroot, so:
  - absolute symlinks get the rootfs's real location in front (vmrun takes it off again on readlink)
  - hard links become symlinks to the first name, marked with "/./" so that vmrun can hide them
  - /dev and /proc entries point at the phone's own; /proc files Android hides get stand-ins
  - a user "ubuntu" exists whose uid is the app's own
"""
import argparse, io, os, posixpath, secrets, stat, sys, tarfile

ap = argparse.ArgumentParser()
ap.add_argument("src")
ap.add_argument("--uid", type=int, required=True)
ap.add_argument("--root", default="/data/data/com.vmable.dev/files/u")
a = ap.parse_args()
SRC, ROOT, UID = os.path.abspath(a.src), a.root.rstrip("/"), a.uid

SKIP = {"dev", "proc", "sys", "run", "tmp", "boot", "cdrom", "snap", "usr/lib/snapd", "usr/lib/firmware", "usr/lib/modules",
        "etc/resolv.conf", "etc/machine-id", "etc/hostname", "etc/hosts", "etc/apt/sources.list.d", "var/lib/dbus/machine-id"}
# the phone's own files, visible in the guest under the same name (keep in step with binds[] in vmrun.c)
HOST = ["null", "zero", "full", "random", "urandom", "tty", "ptmx", "pts", "fd", "stdin", "stdout", "stderr", "kgsl-3d0", "dma_heap"]

out = tarfile.open(fileobj=sys.stdout.buffer, mode="w|", format=tarfile.GNU_FORMAT, bufsize=1 << 20)


def add(name, mode=0o644, data=None, link=None, kind=None, mtime=0):
    t = tarfile.TarInfo(name)
    t.mode, t.mtime = mode, mtime
    if link is not None:
        t.type, t.linkname, t.mode = tarfile.SYMTYPE, link, 0o777
    elif data is not None:
        t.size = len(data)
    else:
        t.type = kind or tarfile.DIRTYPE
    out.addfile(t, io.BytesIO(data) if data is not None else None)


def fix_link(where, target):
    """target of the symlink `where` (relative to the rootfs) as it must be stored"""
    if target.startswith("/"):
        if target == "/dev/null" or target.startswith("/proc/"):
            return target
        return ROOT + target
    full = posixpath.normpath("/" + posixpath.join(posixpath.dirname(where), target))
    depth = where.count("/")
    ups = 0
    for part in target.split("/"):  # "../../../usr" from a shallow directory climbs over "/"
        ups += part == ".."
    return ROOT + full if ups > depth else target


seen = {}
for base, dirs, files in os.walk(SRC):
    rel = os.path.relpath(base, SRC)
    rel = "" if rel == "." else rel
    links = [d for d in dirs if os.path.islink(os.path.join(base, d))]
    dirs[:] = sorted(d for d in dirs if d not in links and posixpath.join(rel, d) not in SKIP)
    if rel:
        st = os.lstat(base)
        add(rel, stat.S_IMODE(st.st_mode) & 0o1777 | 0o700, mtime=int(st.st_mtime))
    for f in sorted(files + links):
        name = posixpath.join(rel, f)
        if name in SKIP:
            continue
        path = os.path.join(base, f)
        st = os.lstat(path)
        if stat.S_ISLNK(st.st_mode):
            add(name, link=fix_link(name, os.readlink(path)), mtime=int(st.st_mtime))
        elif stat.S_ISREG(st.st_mode):
            if st.st_nlink > 1:
                first = seen.setdefault((st.st_dev, st.st_ino), name)
                if first != name:
                    add(name, link=ROOT + "/./" + first, mtime=int(st.st_mtime))
                    continue
            if name in ("etc/passwd", "etc/group", "etc/shadow", "etc/gshadow"):
                text = open(path).read()
                text += {
                    "etc/passwd": f"ubuntu:x:{UID}:{UID}:Ubuntu:/home/ubuntu:/bin/bash\n",
                    "etc/shadow": "ubuntu:*:20000:0:99999:7:::\n",
                    "etc/gshadow": "ubuntu:!::\n",
                    # the groups Android gives every app with this uid
                    "etc/group": f"ubuntu:x:{UID}:\naid_inet:x:3003:\naid_everybody:x:9997:\naid_cache:x:{UID + 10000}:\n"
                                 f"aid_shared:x:{UID + 40000}:\naid_compat:x:99909997:\n",
                }[name]
                add(name, 0o644, text.encode())
                continue
            t = tarfile.TarInfo(name)
            t.size, t.mtime = st.st_size, int(st.st_mtime)
            t.mode = stat.S_IMODE(st.st_mode) & 0o777 | 0o600
            with open(path, "rb") as fh:
                out.addfile(t, fh)

# --- /dev, /proc, /sys, /run, /tmp
add("dev", 0o755)
for d in HOST:
    add("dev/" + d, link="/dev/" + d)
add("dev/shm", 0o1777)
add("proc", link="/proc")
for d in ("sys", "sys/class", "sys/bus", "sys/block", "sys/dev", "sys/dev/char", "sys/dev/block", "sys/devices", "sys/devices/system",
          "sys/fs", "sys/fs/cgroup", "sys/kernel", "sys/module", "boot", "run", "run/dbus", "run/user", "root", "mnt", "media", "srv"):
    add(d, 0o755)
add("sys/devices/system/cpu", link="/sys/devices/system/cpu")
for d in ("tmp", "tmp/.X11-unix", "tmp/.ICE-unix", "run/lock", "var/tmp"):
    add(d, 0o1777)
add(f"run/user/{UID}", 0o700)

# --- /etc
mid = secrets.token_hex(16) + "\n"
add("etc/machine-id", data=mid.encode())
add("var/lib/dbus", 0o755)
add("var/lib/dbus/machine-id", link=ROOT + "/etc/machine-id")
add("etc/hostname", data=b"vmable\n")
add("etc/hosts", data=b"127.0.0.1 localhost vmable\n::1 localhost ip6-localhost ip6-loopback\n")
add("etc/resolv.conf", data=b"nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
add("etc/apt/sources.list.d", 0o755)
add("etc/apt/sources.list.d/ubuntu.sources", data=b"""Types: deb
URIs: http://ports.ubuntu.com/ubuntu-ports/
Suites: stonking stonking-updates stonking-security
Components: main restricted universe multiverse
Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
""")

# --- home
add("home/ubuntu", 0o755)
skel = os.path.join(SRC, "etc/skel")
for f in sorted(os.listdir(skel)):
    p = os.path.join(skel, f)
    if os.path.isfile(p):
        add("home/ubuntu/" + f, data=open(p, "rb").read())

# --- stand-ins for /proc files the phone refuses to show an app
add(".vmable", 0o755)
fake = {
    "stat": "cpu  0 0 0 0 0 0 0 0 0 0\n" + "".join(f"cpu{i} 0 0 0 0 0 0 0 0 0 0\n" for i in range(8)) +
            "intr 0\nctxt 0\nbtime 1700000000\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n",
    "uptime": "1000.00 8000.00\n",
    "loadavg": "0.50 0.50 0.50 1/500 1000\n",
    "version": "Linux version 6.1.0 (vmable) #1 SMP PREEMPT\n",
    "vmstat": "pgpgin 0\npgpgout 0\npswpin 0\npswpout 0\npgfault 0\npgmajfault 0\noom_kill 0\n",
    "filesystems": "nodev\tproc\nnodev\ttmpfs\n\text4\n",
    "mounts": "/dev/root / ext4 rw,relatime 0 0\nproc /proc proc rw,nosuid,nodev,noexec,relatime 0 0\n",
    "self/mounts": "/dev/root / ext4 rw,relatime 0 0\nproc /proc proc rw,nosuid,nodev,noexec,relatime 0 0\n",
    "self/mountinfo": "21 1 8:1 / / rw,relatime shared:1 - ext4 /dev/root rw\n22 21 0:20 / /proc rw,nosuid,nodev,noexec,relatime shared:2 - proc proc rw\n",
    "1/cgroup": "0::/init.scope\n",       # programs look at process 1 to learn whether systemd runs the session
    "1/comm": "init\n",
    "sys/kernel/osrelease": "6.1.0\n",
    "sys/kernel/pid_max": "4194304\n",
    "sys/kernel/cap_last_cap": "40\n",
    "sys/kernel/overflowuid": "65534\n",
    "sys/kernel/overflowgid": "65534\n",
    "sys/kernel/ngroups_max": "65536\n",
    "sys/kernel/hostname": "vmable\n",
    "sys/fs/pipe-max-size": "1048576\n",
    "sys/fs/file-max": "1000000\n",
    "sys/fs/inotify/max_user_watches": "65536\n",
    "sys/net/core/somaxconn": "4096\n",
    "sys/vm/overcommit_memory": "1\n",
    "sys/vm/max_map_count": "65530\n",
}
made = set()
for name, text in fake.items():
    parts = ("proc/" + name).split("/")
    for i in range(1, len(parts)):
        d = ".vmable/" + "/".join(parts[:i])
        if d not in made:
            made.add(d)
            add(d, 0o755)
    add(".vmable/proc/" + name, data=text.encode())
out.close()
