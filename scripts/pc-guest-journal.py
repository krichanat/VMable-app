#!/usr/bin/env python3
"""Boot a guest disk (via a throw-away overlay) on the PC and print its previous-boot journal.

Used to see why something failed on the tablet: copy the tablet's disk.qcow2 here, then
  python3 -I scripts/pc-guest-journal.py vm/tablet-pull.qcow2 vm/tablet-pull-vars.fd
"""
import base64, os, shutil, subprocess, sys, tempfile
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import importlib.util
spec = importlib.util.spec_from_file_location("t", os.path.join(os.path.dirname(os.path.abspath(__file__)), "pc-test-guest.py"))
t = importlib.util.module_from_spec(spec); spec.loader.exec_module(t)
R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

SCRIPT = r"""
echo "=== boots"; journalctl --list-boots --no-pager | tail -3
echo "=== session / gdm (prev boot)"
journalctl -b -1 --no-pager -o short-monotonic -u gdm -u 'user@1000*' _UID=1000 2>/dev/null | grep -iE 'gnome-shell|mutter|gdm|session|fail|error|egl|gl|virgl|drm|crash|segfault|abort|wayland' | tail -80
echo "=== kernel drm/virtio (prev boot)"
journalctl -b -1 -k --no-pager -o short-monotonic | grep -iE 'virtio|drm|gpu|segfault|oom' | tail -30
echo "=== coredumps"; coredumpctl list --no-pager 2>&1 | tail -5
"""


def main():
    disk, vars_ = sys.argv[1], sys.argv[2]
    w = tempfile.mkdtemp()
    ov = f"{w}/ov.qcow2"
    subprocess.run(["qemu-img", "create", "-f", "qcow2", "-F", "qcow2", "-b", os.path.abspath(disk), ov], check=True, stdout=subprocess.DEVNULL)
    shutil.copy(vars_, f"{w}/vars.fd")
    args = [t.QEMU, "-M", "virt,highmem=on,gic-version=3,virtualization=off",
            "-accel", "tcg,thread=multi,tb-size=512", "-cpu", "cortex-a76", "-smp", "6", "-m", "3072",
            "-drive", f"if=pflash,format=raw,readonly=on,file={R}/firmware/vmable-code.fd",
            "-drive", f"if=pflash,format=raw,file={w}/vars.fd",
            "-device", "virtio-gpu-pci,xres=1280,yres=800", "-display", "none", "-L", f"{R}/qemu/pc-bios",
            "-drive", f"file={ov},if=none,id=sys,format=qcow2,cache=unsafe",
            "-device", "nvme,drive=sys,serial=VMABLE0001", "-device", "virtio-rng-pci", "-nic", "none",
            "-serial", f"unix:{w}/serial.sock,server=on,wait=off", "-no-user-config", "-nodefaults"]
    qemu = subprocess.Popen(args, stdout=open(f"{w}/qemu.log", "w"), stderr=subprocess.STDOUT)
    try:
        import time
        for _ in range(100):
            if os.path.exists(f"{w}/serial.sock"):
                break
            time.sleep(0.1)
        con = t.Console(f"{w}/serial.sock")
        con.read_until(r"login: ?$", 900)
        con.write(t.USER + "\n"); con.read_until(r"Password: ?$", 30)
        con.write(t.PASSWORD + "\n"); con.read_until(r"\$ ?$", 60)
        con.write("export PS1='$ ' TERM=dumb; stty -echo cols 250\n"); time.sleep(1)
        with con.cv:
            con.buf = ""
        b64 = base64.b64encode(SCRIPT.encode()).decode()
        print(con.run(f"echo {b64} | base64 -d > /tmp/j.sh && echo {t.PASSWORD} | sudo -S -p '' sh /tmp/j.sh 2>&1", 300))
    finally:
        qemu.kill(); qemu.wait()
        shutil.rmtree(w, ignore_errors=True)


if __name__ == "__main__":
    main()
