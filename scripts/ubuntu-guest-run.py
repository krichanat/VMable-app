#!/usr/bin/env python3
"""
Boot an Ubuntu image on the PC (same machine as the tablet: virt, cortex-a76, NVMe, UEFI), log in on
the serial console, run a shell script as root with internet access, then power off cleanly.
Use it to set up a guest on the fast PC and copy disk.qcow2 + vars.fd to the tablet afterwards
(the CPU model must stay cortex-a76, or installed software may use instructions the tablet's
emulated CPU lacks). The screen opens in Remmina (VNC :10) so the run can be watched.

Usage: python3 -I scripts/ubuntu-guest-run.py --disk D.qcow2 --vars V.fd --script setup.sh
       [--no-window] [--timeout SECONDS]
"""
import base64, importlib.util, os, shutil, subprocess, sys, time

here = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("pct", f"{here}/pc-test-guest.py")
t = importlib.util.module_from_spec(spec); spec.loader.exec_module(t)
R, W = t.R, t.W


def arg(name, default=None):
    return sys.argv[sys.argv.index(name) + 1] if name in sys.argv else default


def main():
    disk, vars_fd, script = arg("--disk", t.DISK), arg("--vars", t.VARS), arg("--script")
    timeout = int(arg("--timeout", "3600"))
    if not script:
        sys.exit(__doc__)
    body = open(script).read()
    os.makedirs(W, exist_ok=True)
    args = [t.QEMU, "-name", "vmable-ubuntu-setup",
            "-M", "virt,highmem=on,gic-version=3,virtualization=off",
            "-accel", "tcg,thread=multi,tb-size=512", "-cpu", "cortex-a76", "-smp", "6", "-m", "3072",
            "-drive", f"if=pflash,format=raw,readonly=on,file={R}/firmware/vmable-code.fd",
            "-drive", f"if=pflash,format=raw,file={vars_fd}",
            "-device", "virtio-gpu-pci,xres=1280,yres=800",
            "-display", "none", "-vnc", "127.0.0.1:10", "-L", f"{R}/qemu/pc-bios",
            "-device", "qemu-xhci,id=xhci", "-device", "usb-kbd,bus=xhci.0", "-device", "usb-tablet,bus=xhci.0",
            "-drive", f"file={disk},if=none,id=sys,format=qcow2,cache=writeback,aio=threads,discard=unmap",
            "-device", "nvme,drive=sys,serial=VMABLE0001",
            "-netdev", "user,id=net0", "-device", "virtio-net-pci,netdev=net0,romfile=",
            "-device", "virtio-rng-pci", "-rtc", "base=utc,clock=host",
            "-serial", f"unix:{W}/serial.sock,server=on,wait=off", "-no-user-config", "-nodefaults"]
    qemu = subprocess.Popen(args, stdout=open(f"{W}/qemu.log", "w"), stderr=subprocess.STDOUT)
    viewer = None
    if "--no-window" not in sys.argv and shutil.which("remmina"):
        time.sleep(1.5)
        viewer = subprocess.Popen(["remmina", "-c", "vnc://127.0.0.1:5910"],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    ok = False
    t0 = time.time()
    try:
        for _ in range(100):
            if os.path.exists(f"{W}/serial.sock"):
                break
            time.sleep(0.1)
        con = t.Console(f"{W}/serial.sock")
        con.read_until(r"login: ?$", 900)
        print(f"login prompt after {time.time() - t0:.0f} s", flush=True)
        con.write(t.USER + "\n"); con.read_until(r"Password: ?$", 30)
        con.write(t.PASSWORD + "\n"); con.read_until(r"\$ ?$", 60)
        con.write("export PS1='$ ' TERM=dumb; stty -echo cols 200\n"); time.sleep(1)
        with con.cv:
            con.buf = ""
        b64 = base64.b64encode(body.encode()).decode()
        out = con.run(f"echo {b64} | base64 -d > /tmp/run.sh && echo {t.PASSWORD} | sudo -S -p '' sh /tmp/run.sh 2>&1; echo rc=$?", timeout)
        print(out)
        ok = out.strip().endswith("rc=0")
        con.write(f"echo {t.PASSWORD} | sudo -S -p '' poweroff\n")
        qemu.wait(300)
    finally:
        if qemu.poll() is None:
            qemu.kill(); qemu.wait()
        if viewer:
            viewer.terminate()
        shutil.rmtree(W, ignore_errors=True)
    print(f"done in {time.time() - t0:.0f} s:", "OK" if ok else "FAILED")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
