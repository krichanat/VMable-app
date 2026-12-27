#!/usr/bin/env python3
"""
PC test of the Linux guest tools (clipboard) with the Ubuntu image, the same way the app runs them:
  - tools drive: assets/guest/linux as a read-only vvfat USB drive labelled VMABLETOOLS
  - clipboard channel: guest TCP 10.0.2.100:7777 -> QEMU guestfwd -> unix socket (the app's side)
Steps: install the GNOME extension from the drive, restart the GNOME session, then send text
Android -> guest and guest -> Android. The guest screen is shown in a Remmina window.
Usage: python3 -I scripts/pc-test-clipboard.py [--keep] [--no-window]
"""
import base64, importlib.util, os, shutil, socket, subprocess, sys, time

here = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("pct", f"{here}/pc-test-guest.py")
t = importlib.util.module_from_spec(spec); spec.loader.exec_module(t)
R, W = t.R, t.W
TOOLS = f"{R}/android/app/src/main/assets/guest/linux"
UUID = "vmable-clipboard@vmable.dev"
GTK_HELPER = """import sys, gi
gi.require_version('Gtk', '3.0')
from gi.repository import Gtk, Gdk, GLib
cb = Gtk.Clipboard.get(Gdk.SELECTION_CLIPBOARD)
if sys.argv[1] == 'get':
    print(cb.wait_for_text() or '')
else:
    cb.set_text(sys.argv[2], -1)
    GLib.timeout_add(8000, Gtk.main_quit)
    Gtk.main()
"""


class Clip:
    """The app's side of the clipboard channel (ClipboardSync.kt)."""
    def __init__(self, path):
        self.s = socket.socket(socket.AF_UNIX); self.s.connect(path); self.buf = b""

    def send(self, text):
        self.s.sendall(b"T " + base64.b64encode(text.encode()) + b"\n")

    def recv(self, timeout):
        end = time.time() + timeout
        while b"\n" not in self.buf:
            self.s.settimeout(max(0.1, end - time.time()))
            try:
                d = self.s.recv(65536)
            except socket.timeout:
                return None
            if not d:
                return None
            self.buf += d
        line, self.buf = self.buf.split(b"\n", 1)
        return base64.b64decode(line[2:]).decode() if line.startswith(b"T ") else None


def main():
    failed = ['not run']
    subprocess.run(["qemu-img", "create", "-q", "-f", "qcow2", "-b", t.DISK, "-F", "qcow2", f"{W}/overlay.qcow2"], check=True)
    shutil.copy(t.VARS, f"{W}/vars.fd")
    args = [t.QEMU, "-name", "vmable-pctest-clip",
            "-M", "virt,highmem=on,gic-version=3,virtualization=off",
            "-accel", "tcg,thread=multi,tb-size=512", "-cpu", "cortex-a76", "-smp", "6", "-m", "3072",
            "-drive", f"if=pflash,format=raw,readonly=on,file={R}/firmware/vmable-code.fd",
            "-drive", f"if=pflash,format=raw,file={W}/vars.fd",
            "-device", "virtio-gpu-pci,xres=1280,yres=800",
            "-display", "none", "-vnc", "127.0.0.1:9", "-L", f"{R}/qemu/pc-bios",
            "-device", "qemu-xhci,id=xhci,p2=8,p3=8",
            "-device", "usb-kbd,bus=xhci.0", "-device", "usb-tablet,bus=xhci.0",
            "-drive", f"file={W}/overlay.qcow2,if=none,id=sys,format=qcow2,cache=unsafe,aio=threads",
            "-device", "nvme,drive=sys,serial=VMABLE0001",
            # exactly as QemuCommand.kt builds them
            "-drive", f"if=none,id=tools,format=raw,readonly=on,file.driver=vvfat,file.dir={TOOLS},file.label=VMABLETOOLS",
            "-device", "usb-storage,drive=tools,bus=xhci.0,removable=on",
            "-chardev", f"socket,id=clip,path={W}/clip.sock,server=on,wait=off",
            "-netdev", "user,id=net0,guestfwd=tcp:10.0.2.100:7777-chardev:clip",
            "-device", "virtio-net-pci,netdev=net0",
            "-device", "virtio-rng-pci",
            "-serial", f"unix:{W}/serial.sock,server=on,wait=off",
            "-no-user-config", "-nodefaults"]
    qemu = subprocess.Popen(args, stdout=open(f"{W}/qemu.log", "w"), stderr=subprocess.STDOUT)
    viewer = None
    if "--no-window" not in sys.argv and shutil.which("remmina"):
        time.sleep(1.5)
        viewer = subprocess.Popen(["remmina", "-c", "vnc://127.0.0.1:5909"],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(100):
            if os.path.exists(f"{W}/serial.sock") and os.path.exists(f"{W}/clip.sock"):
                break
            time.sleep(0.1)
        con = t.Console(f"{W}/serial.sock")
        clip = Clip(f"{W}/clip.sock")
        t0 = time.time()
        con.read_until(r"login: ?$", 900)
        print(f"guest booted to login in {time.time() - t0:.0f} s", flush=True)
        con.write(t.USER + "\n"); con.read_until(r"Password: ?$", 30)
        con.write(t.PASSWORD + "\n"); con.read_until(r"\$ ?$", 60)
        con.write("export PS1='$ ' TERM=dumb; stty -echo cols 200\n"); time.sleep(1)
        with con.cv:
            con.buf = ""
        sudo = f"echo {t.PASSWORD} | sudo -S -p ''"
        env = "XDG_RUNTIME_DIR=/run/user/$(id -u) WAYLAND_DISPLAY=wayland-0 DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/$(id -u)/bus"

        dev = con.run("lsblk -rno PATH,LABEL | awk '$2==\"VMABLETOOLS\"{print $1}' | head -1")
        t.check("tools: VMABLETOOLS drive visible in the guest", dev.startswith("/dev/"), dev)
        out = con.run(f"{sudo} mkdir -p /mnt/vt && {sudo} mount -o ro {dev} /mnt/vt; ls /mnt/vt; "
                      f"cd /tmp && {sudo} sh /mnt/vt/install.sh 2>&1; cd ~", 120)
        t.check("tools: install.sh installs the extension", "installed" in out, out.replace("\n", " | "))

        # The image boots straight into the desktop with the extension (scripts/ubuntu-apply-fixes.py).
        state = ""
        for _ in range(60):
            state = con.run(f"{env} gnome-extensions info {UUID} 2>&1 | grep -i state", 60)
            if "ACTIVE" in state.upper() and "INACTIVE" not in state.upper():
                break
            time.sleep(5)
        t.check("tools: extension running in GNOME Shell", "ACTIVE" in state.upper() and "INACTIVE" not in state.upper(), state)
        conn = ""
        for _ in range(20):
            conn = con.run("ss -tn | grep -c '10.0.2.100:7777' || true")
            if conn.strip() not in ("", "0"):
                break
            time.sleep(2)
        t.check("clipboard: extension connected to the app channel", conn.strip() not in ("", "0"), conn)

        # Guest-side reader/writer with nothing extra installed: GTK 3 as an X11 client of Xwayland;
        # GNOME bridges the X11 and Wayland clipboards, so this sees what the extension does.
        helper = base64.b64encode(GTK_HELPER.encode()).decode()
        con.run(f"echo {helper} | base64 -d > /tmp/clipcheck.py")
        xenv = "env $(systemctl --user show-environment | grep -E '^(DISPLAY|XAUTHORITY)=' | tr '\\n' ' ') GDK_BACKEND=x11"

        text = "สวัสดีจาก Android · VMable clipboard ✓"
        clip.send(text)
        got = ""
        for _ in range(10):
            time.sleep(1)
            got = con.run(f"{xenv} timeout 20 python3 /tmp/clipcheck.py get 2>&1", 60)
            if got == text:
                break
        t.check("clipboard: Android -> Ubuntu", got == text, got)

        back = "copied in Ubuntu ✓ เทส"
        con.run(f"({xenv} timeout 20 python3 /tmp/clipcheck.py set '{back}' >/dev/null 2>&1 &)")
        rx = clip.recv(25)
        t.check("clipboard: Ubuntu -> Android", rx == back, repr(rx))
    finally:
        failed = [n for n, ok in t.results if not ok]
        print(f"{len(t.results) - len(failed)}/{len(t.results)} passed" + (f"; failed: {failed}" if failed else ""))
        qemu.kill(); qemu.wait()
        if viewer:
            viewer.terminate()
        if "--keep" in sys.argv:
            print("logs kept in", W)
        else:
            shutil.rmtree(W, ignore_errors=True)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
