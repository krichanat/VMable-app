#!/usr/bin/env python3
"""Pack everything the native Ubuntu gets from us, as one tar for the app to unpack over Ubuntu's own files.

usage: native-parts.py [--root HOSTDIR] TREE... > parts.tar

TREEs are directories laid out like "/" (our programs, our Mesa); this adds what an app cannot have on Android:
  - /dev and /proc lead to the phone's own; /proc files Android hides get stand-ins, /sys starts empty
  - /etc files that Ubuntu's installer would write
Nothing in here replaces a file of an Ubuntu package. (HOSTDIR must be the real path: /data/user/0 is a symlink.)
"""
import argparse, io, os, posixpath, stat, sys, tarfile

ap = argparse.ArgumentParser()
ap.add_argument("trees", nargs="+")
ap.add_argument("--root", default="/data/data/com.vmable.dev/files/u")
a = ap.parse_args()
ROOT = a.root.rstrip("/")

# the phone's own files, visible in the guest under the same name (keep in step with binds[] in vmrun.c)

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


for tree in a.trees:
    for base, dirs, files in os.walk(tree):
        rel = os.path.relpath(base, tree)
        rel = "" if rel == "." else rel
        links = [d for d in dirs if os.path.islink(os.path.join(base, d))]
        dirs[:] = sorted(d for d in dirs if d not in links)
        if rel:
            add(rel, 0o755)
        for f in sorted(files + links):
            path, name = os.path.join(base, f), posixpath.join(rel, f)
            st = os.lstat(path)
            if stat.S_ISLNK(st.st_mode):
                to = os.readlink(path)
                add(name, link=ROOT + to if to.startswith("/") else to, mtime=int(st.st_mtime))
            elif f != ".keep":
                t = tarfile.TarInfo(name)
                t.size, t.mtime, t.mode = st.st_size, int(st.st_mtime), stat.S_IMODE(st.st_mode) & 0o755 | 0o644
                with open(path, "rb") as fh:
                    out.addfile(t, fh)

# --- /dev, /proc, /sys, /run, /tmp. The links to Android's own (UbuntuSetup.ANDROIDS) are the app's to make: tar does not
# write over a link that leads out of the directory.
add("dev", 0o755)
add("dev/shm", 0o1777)
for d in ("sys", "sys/class", "sys/bus", "sys/block", "sys/dev", "sys/dev/char", "sys/dev/block", "sys/devices", "sys/devices/system",
          "sys/fs", "sys/fs/cgroup", "sys/kernel", "sys/module", "boot", "run", "run/dbus", "run/user", "root", "mnt", "media", "srv"):
    add(d, 0o755)
for d in ("tmp", "tmp/.X11-unix", "tmp/.ICE-unix", "run/lock", "var/tmp"):
    add(d, 0o1777)

add(".vmable", 0o755)

# --- files that are the user's to change afterwards: vmable-setup copies them once, an update of the app leaves them alone
FIRST = ".vmable/first/"
for d in ("", "var", "var/lib", "var/lib/dbus", "etc", "etc/apt", "etc/apt/sources.list.d"):
    add((FIRST + d).rstrip("/"), 0o755)
add(FIRST + "var/lib/dbus/machine-id", link=ROOT + "/etc/machine-id")
add(FIRST + "etc/hostname", data=b"vmable\n")
add(FIRST + "etc/hosts", data=b"127.0.0.1 localhost vmable\n::1 localhost ip6-localhost ip6-loopback\n")
add(FIRST + "etc/resolv.conf", data=b"nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
add(FIRST + "etc/apt/sources.list.d/ubuntu.sources", data=b"""Types: deb
URIs: http://ports.ubuntu.com/ubuntu-ports/
Suites: stonking stonking-updates stonking-security
Components: main restricted universe multiverse
Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
""")

# --- stand-ins for /proc files the phone refuses to show an app
fake = {
    "stat": "cpu  0 0 0 0 0 0 0 0 0 0\n" + "".join(f"cpu{i} 0 0 0 0 0 0 0 0 0 0\n" for i in range(8)) +
            "intr 0\nctxt 0\nbtime 1700000000\nprocesses 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n",
    "uptime": "1000.00 8000.00\n",
    "loadavg": "0.50 0.50 0.50 1/500 1000\n",
    "version": "Linux version 6.1.0 (vmable) #1 SMP PREEMPT\n",
    "vmstat": "pgpgin 0\npgpgout 0\npswpin 0\npswpout 0\npgfault 0\npgmajfault 0\noom_kill 0\n",
    "filesystems": "nodev\tproc\nnodev\ttmpfs\n\text4\n",
    "mounts": "/dev/sda / ext4 rw,relatime 0 0\nproc /proc proc rw,nosuid,nodev,noexec,relatime 0 0\n",
    "self/mounts": "/dev/sda / ext4 rw,relatime 0 0\nproc /proc proc rw,nosuid,nodev,noexec,relatime 0 0\n",
    "self/ns/user": "",                   # namespaces: the phone's kernel has none, vmrun answers for them
    "self/ns/pid": "",
    "self/setgroups": "deny\n",
    "self/uid_map": "         0          0 4294967295\n",
    "self/gid_map": "         0          0 4294967295\n",
    "self/mountinfo": "21 1 8:0 / / rw,relatime shared:1 - ext4 /dev/sda rw\n22 21 0:20 / /proc rw,nosuid,nodev,noexec,relatime shared:2 - proc proc rw\n",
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
