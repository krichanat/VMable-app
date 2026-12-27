#!/usr/bin/env python3
"""
PC test of VMable's guest integration without the tablet.

Boots the Ubuntu ARM64 test disk (vm/ubuntu, made by prepare-ubuntu.sh) in the PC build of our
patched QEMU with the same devices the app uses, then plays the app's part over the same channels:

  battery  - VMABLE_IN_BATTERY on the bridge socket -> ACPI battery in the guest (/sys/class/power_supply)
  touch    - VMABLE_IN_TOUCH(+FRAME) -> usb-vmable-touch -> guest evdev multitouch events
  mouse    - VMABLE_IN_ABS -> usb-tablet absolute pointer events in the guest
  fastdisk - the app's NBD server (usbdisk.cpp, file backend) -> QMP blockdev-add nbd +
             device_add nvme on a spare pcie-root-port -> guest block device, data checked
             both ways, then hot-unplug

The disk is never modified (qcow2 overlay in a temp dir). Guest login is the test account from
guest/linux/README.txt.

The VM screen opens in a Remmina window (VNC; the PC QEMU build has no GTK/SDL). --no-window to skip.

Usage: scripts/pc-test-guest.py [--keep] [--no-window]   (needs the NBD test server: scripts/test-usbdisk.sh builds it)
"""
import json, os, re, select, shutil, socket, struct, subprocess, sys, tempfile, time

R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
QEMU = os.environ.get("QEMU", f"{R}/third_party/build-host/qemu/qemu-system-aarch64")
DISK = f"{R}/vm/ubuntu/disk.qcow2"
VARS = f"{R}/vm/ubuntu/vars.fd"
USER, PASSWORD = "user", "user"   # test account (guest/linux/README.txt)

W = tempfile.mkdtemp(prefix="vmable-pctest-")
results = []


def check(name, ok, detail=""):
    results.append((name, ok))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


# ---------------------------------------------------------------------------------------- QMP
class Qmp:
    def __init__(self, path):
        self.s = socket.socket(socket.AF_UNIX)
        self.s.connect(path)
        self.s.settimeout(30)
        self.f = self.s.makefile("rw")
        json.loads(self.f.readline())
        self.cmd("qmp_capabilities")

    def cmd(self, name, **args):
        self.f.write(json.dumps({"execute": name, "arguments": args} if args else {"execute": name}) + "\n")
        self.f.flush()
        while True:
            r = json.loads(self.f.readline())
            if "event" in r:
                continue
            if "error" in r:
                raise RuntimeError(f"{name}: {r['error']['desc']}")
            return r["return"]


# ------------------------------------------------------------------------------------- bridge
class Bridge:
    """The app's side of vmable-bridge (SOCK_SEQPACKET, struct VmableMsg {u32 type; i32 a..e})."""
    IN_ABS, IN_BTN, IN_TOUCH, IN_ACK, IN_TOUCH_FRAME, IN_BATTERY = 2, 3, 6, 7, 9, 11
    EV_UPDATE = 3

    def __init__(self, path):
        self.s = socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.s.connect(path)

    def send(self, t, a=0, b=0, c=0, d=0, e=0):
        self.s.send(struct.pack("<I5i", t, a, b, c, d, e))

    def pump(self):
        """Drain QEMU messages (close passed fds, ACK frame updates so QEMU keeps going)."""
        while select.select([self.s], [], [], 0)[0]:
            msg, anc, _, _ = self.s.recvmsg(24, socket.CMSG_SPACE(16))
            for lvl, typ, data in anc:
                if lvl == socket.SOL_SOCKET and typ == socket.SCM_RIGHTS:
                    for fd in struct.unpack(f"{len(data) // 4}i", data[: len(data) // 4 * 4]):
                        os.close(fd)
            if len(msg) == 24:
                t, a, b, c, d, e = struct.unpack("<I5i", msg)
                if t == self.EV_UPDATE:
                    self.send(self.IN_ACK, e)


# ------------------------------------------------------------------------------------- serial
class Console:
    """
    Serial console. A thread drains the socket all the time: if nobody reads, the socket fills up,
    the guest's next UART write blocks inside QEMU while it holds the big lock, and the whole VM
    (QMP, input, everything) stalls.
    """
    def __init__(self, path):
        import threading
        self.s = socket.socket(socket.AF_UNIX)
        self.s.connect(path)
        self.buf = ""
        self.cv = threading.Condition()
        import codecs   # incremental: a UTF-8 character can be split across two reads
        self.dec = codecs.getincrementaldecoder("utf-8")("replace")
        threading.Thread(target=self._reader, daemon=True).start()

    def _reader(self):
        while True:
            try:
                data = self.s.recv(65536)
            except OSError:
                data = b""
            with self.cv:
                if not data:
                    self.closed = True
                    self.cv.notify_all()
                    return
                self.buf += self.dec.decode(data)
                if len(self.buf) > (1 << 20):
                    self.buf = self.buf[-(1 << 19):]
                self.cv.notify_all()

    closed = False

    def read_until(self, pattern, timeout):
        end = time.time() + timeout
        rx = re.compile(pattern)
        with self.cv:
            while True:
                m = rx.search(self.buf)
                if m:
                    out, self.buf = self.buf[: m.end()], self.buf[m.end():]
                    return out
                left = end - time.time()
                if left <= 0 or self.closed:
                    raise TimeoutError(f"waiting for {pattern!r}; tail: {self.buf[-400:]!r}")
                self.cv.wait(min(left, 0.5))

    def write(self, text):
        self.s.sendall(text.encode())

    def run(self, command, timeout=60):
        """Run a shell command, return its output (between unique markers)."""
        tag = f"__V{int(time.time() * 1000) % 100000000}__"
        self.write(f"echo {tag}B; {command}; echo {tag}E\n")
        out = self.read_until(rf"(?m)^{tag}E\r?$", timeout)
        start = out.rfind(f"{tag}B")
        body = out[start + len(tag) + 1: out.rfind(f"{tag}E")]
        return body.replace("\r", "").strip("\n")


def main():
    keep = "--keep" in sys.argv
    subprocess.run(["qemu-img", "create", "-q", "-f", "qcow2", "-b", DISK, "-F", "qcow2", f"{W}/overlay.qcow2"], check=True)
    shutil.copy(VARS, f"{W}/vars.fd")
    srv_bin = f"{W}/nbdsrv"
    build_nbd_server(srv_bin)

    args = [QEMU, "-name", "vmable-pctest",
            "-M", "virt,highmem=on,gic-version=3,virtualization=off",
            "-accel", "tcg,thread=multi,tb-size=512", "-cpu", "cortex-a76", "-smp", "6", "-m", "2560",
            "-drive", f"if=pflash,format=raw,readonly=on,file={R}/firmware/vmable-code.fd",
            "-drive", f"if=pflash,format=raw,file={W}/vars.fd",
            "-device", "virtio-gpu-pci,xres=1280,yres=800",
            "-object", f"vmable-bridge,id=wb,path={W}/bridge.sock,refresh-ms=100",
            "-display", "none", "-vnc", "127.0.0.1:9", "-L", f"{R}/qemu/pc-bios",
            "-device", "qemu-xhci,id=xhci,p2=8,p3=8",
            "-device", "usb-kbd,bus=xhci.0", "-device", "usb-tablet,bus=xhci.0",
            "-device", "usb-mouse,bus=xhci.0", "-device", "usb-vmable-touch,bus=xhci.0",
            # same spare hot-plug ports as QemuCommand.kt (QemuHotplug)
            "-device", "pcie-root-port,id=hp0,chassis=20", "-device", "pcie-root-port,id=hp1,chassis=21",
            "-drive", f"file={W}/overlay.qcow2,if=none,id=sys,format=qcow2,cache=unsafe,aio=threads",
            "-device", "nvme,drive=sys,serial=VMABLE0001",
            "-device", "virtio-rng-pci", "-nic", "none",
            "-serial", f"unix:{W}/serial.sock,server=on,wait=off",
            "-qmp", f"unix:{W}/qmp.sock,server=on,wait=off",
            "-no-user-config", "-nodefaults"]
    log = open(f"{W}/qemu.log", "w")
    if os.environ.get("QEMU_GDB"):
        # Debug: run under gdb; on a hang we SIGINT QEMU and gdb prints every thread's stack.
        args = ["gdb", "-q", "-batch", "-ex", "handle SIGUSR1 SIGUSR2 SIGPIPE nostop noprint pass",
                "-ex", "run", "-ex", "thread apply all bt 25", "--args"] + args
    qemu = subprocess.Popen(args, stdout=log, stderr=subprocess.STDOUT)
    nbd = viewer = None
    if "--no-window" not in sys.argv and shutil.which("remmina"):
        time.sleep(1.5)
        viewer = subprocess.Popen(["remmina", "-c", "vnc://127.0.0.1:5909"],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(100):
            if all(os.path.exists(f"{W}/{s}") for s in ("serial.sock", "qmp.sock", "bridge.sock")):
                break
            time.sleep(0.1)
        con = Console(f"{W}/serial.sock")
        qmp = Qmp(f"{W}/qmp.sock")
        br = Bridge(f"{W}/bridge.sock")
        # Battery state before boot, like the app does right after connecting.
        br.send(Bridge.IN_BATTERY, 73, 0b10, 4200, 7800)

        t0 = time.time()
        while True:   # keep the bridge drained while Linux boots
            br.pump()
            try:
                con.read_until(r"login: ?$", 2)
                break
            except TimeoutError:
                if time.time() - t0 > 900:
                    raise
                con.write("\n") if int(time.time() - t0) % 30 == 0 else None
        print(f"guest booted to login in {time.time() - t0:.0f} s", flush=True)
        con.write(USER + "\n"); con.read_until(r"Password: ?$", 30)
        con.write(PASSWORD + "\n"); con.read_until(r"\$ ?$", 60)
        con.write("export PS1='$ ' TERM=dumb; stty -echo cols 200\n"); time.sleep(1)
        with con.cv:
            con.buf = ""
        sudo = f"echo {PASSWORD} | sudo -S -p ''"

        # ---- battery ----------------------------------------------------------------------
        ps = con.run("ls /sys/class/power_supply/")
        bat = next((p for p in ps.split() if p.startswith("BAT")), None)
        check("battery: ACPI battery present in guest", bat is not None, ps)
        if bat:
            cap = con.run(f"cat /sys/class/power_supply/{bat}/capacity")
            check("battery: initial level = 73%", cap.strip() == "73", cap)

        # ---- input devices ----------------------------------------------------------------
        devs = con.run("cat /proc/bus/input/devices")
        open(f"{W}/input-devices.txt", "w").write(devs)
        con.run(f"{sudo} true")   # warm up sudo so the readers below start at once
        blocks = devs.split("\n\n")
        name = lambda b: (re.search(r'N: Name="([^"]*)"', b) or [None, ""])[1]
        # hid-multitouch may split the device; take the node that reports ABS_MT_POSITION_X (0x35)
        touch = next((b for b in blocks if "Touch Screen" in name(b)), "")
        tablet = next((b for b in blocks if "Tablet" in name(b)), "")
        tev = re.search(r"event(\d+)", touch)
        aev = re.search(r"event(\d+)", tablet)
        check("touch: VMable touch screen seen by Linux as multitouch", bool(tev), name(touch) if touch else " / ".join(name(b) for b in blocks))
        if tev:
            # Each input_event is 24 bytes on arm64. Count what arrives while we touch.
            con.write(f"( {sudo} timeout 8 cat /dev/input/event{tev.group(1)} | wc -c > /tmp/t.cnt & )\n"); time.sleep(3)
            for slot, (x, y) in enumerate([(8000, 9000), (20000, 15000)]):
                br.send(Bridge.IN_TOUCH, slot, 0, x, y)
            br.send(Bridge.IN_TOUCH_FRAME)
            for i in range(10):
                for slot in range(2):
                    br.send(Bridge.IN_TOUCH, slot, 1, 8000 + i * 300 + slot * 12000, 9000 + i * 200)
                br.send(Bridge.IN_TOUCH_FRAME); time.sleep(0.03)
            for slot in range(2):
                br.send(Bridge.IN_TOUCH, slot, 2, 0, 0)
            br.send(Bridge.IN_TOUCH_FRAME)
            time.sleep(6); br.pump()
            n = int(con.run("cat /tmp/t.cnt").strip() or 0)
            mt = re.search(r"B: ABS=([0-9a-f ]+)", touch)
            absbits = int("".join(f"{int(w, 16):016x}" for w in mt.group(1).split()), 16) if mt else 0
            check("touch: multitouch axes advertised (ABS_MT_POSITION_X/Y)", bool(absbits >> 0x35 & 1 and absbits >> 0x36 & 1),
                  mt.group(1) if mt else "no ABS line")
            check("touch: two-finger gesture delivered as evdev events", n >= 24 * 20, f"{n // 24} events")
        if aev:
            def count(send):
                con.write(f"( {sudo} timeout 7 cat /dev/input/event{aev.group(1)} | wc -c > /tmp/a.cnt & )\n"); time.sleep(3)
                for i in range(30):
                    send(i); br.pump(); time.sleep(0.05)
                time.sleep(5); br.pump()
                return int(con.run("cat /tmp/a.cnt").strip() or 0) // 24
            nq = count(lambda i: qmp.cmd("input-send-event", events=[
                {"type": "abs", "data": {"axis": "x", "value": 1000 + i * 1000}},
                {"type": "abs", "data": {"axis": "y", "value": 2000 + i * 700}}]))
            nb = count(lambda i: br.send(Bridge.IN_ABS, 1000 + i * 1000, 2000 + i * 700))
            print(f"   pointer events seen by the guest: QMP {nq}, bridge {nb}", flush=True)
            check("mouse: reader works (QMP-injected pointer events arrive)", nq >= 10, f"{nq} events")
            check("mouse: absolute pointer moves from the app bridge reach the guest", nb >= 10, f"{nb} events")

        # ---- fast USB disk (NBD -> hot-plugged NVMe) ----------------------------------------
        img = f"{W}/usb.img"
        with open(img, "wb") as f:
            f.write(os.urandom(48 << 20))
        nbd = subprocess.Popen([srv_bin, img, f"{W}/usbdisk-1.sock", "512"], stderr=open(f"{W}/nbd.log", "w"))
        for _ in range(50):
            if os.path.exists(f"{W}/usbdisk-1.sock"):
                break
            time.sleep(0.1)
        before = con.run("lsblk -dno NAME,SIZE,SERIAL")
        qmp.cmd("blockdev-add", driver="nbd", **{"node-name": "ud1", "read-only": False},
                server={"type": "unix", "path": f"{W}/usbdisk-1.sock"})
        qmp.cmd("device_add", driver="nvme", bus="hp0", serial="VMABLEUSB1", id="ud1dev", drive="ud1")
        dev = None
        for _ in range(60):
            br.pump()
            out = con.run("lsblk -dno NAME,SIZE,SERIAL")
            m = re.search(r"^(\S+)\s+48M\s+VMABLEUSB1", out, re.M)
            if m:
                dev = m.group(1)
                break
            time.sleep(1)
        check("fastdisk: hot-plugged NVMe appears in guest (48M, serial VMABLEUSB1)", dev is not None, out.replace("\n", " | "))
        if dev:
            host_sum = subprocess.run(["sha256sum", img], capture_output=True, text=True).stdout.split()[0]
            guest_sum = con.run(f"{sudo} sha256sum /dev/{dev}", 120).split()[0]
            check("fastdisk: guest reads the drive's exact bytes", guest_sum == host_sum, guest_sum[:16])
            con.run(f"{sudo} dd if=/dev/urandom of=/tmp/w.bin bs=1M count=8 status=none; "
                    f"{sudo} dd if=/tmp/w.bin of=/dev/{dev} bs=1M seek=5 oflag=direct conv=fsync status=none", 120)
            gsum = con.run("sha256sum /tmp/w.bin").split()[0]
            with open(img, "rb") as f:
                f.seek(5 << 20)
                import hashlib
                hsum = hashlib.sha256(f.read(8 << 20)).hexdigest()
            check("fastdisk: guest writes land on the drive", gsum == hsum, hsum[:16])
            # Speed inside the guest (TCG on the PC; the tablet number will differ).
            sp = con.run(f"{sudo} dd if=/dev/{dev} of=/dev/null bs=1M iflag=direct 2>&1 | tail -1", 120)
            print("   guest read speed:", sp.strip(), flush=True)
            qmp.cmd("device_del", id="ud1dev")
            gone = False
            for _ in range(40):
                br.pump()
                try:
                    qmp.cmd("qom-get", path="/machine/peripheral/ud1dev", property="type")
                except RuntimeError:
                    gone = True
                    break
                time.sleep(0.5)
            check("fastdisk: hot-unplug completes (guest released the disk)", gone)
            if gone:
                for _ in range(20):   # same retry as UsbController.detachDisk
                    try:
                        qmp.cmd("blockdev-del", **{"node-name": "ud1"})
                        break
                    except RuntimeError:
                        time.sleep(0.25)
                out = con.run("lsblk -dno NAME,SERIAL")
                check("fastdisk: disk gone from guest", "VMABLEUSB1" not in out, out.replace("\n", " | "))
        # ---- battery live update (last: a QEMU without the GED fix powers the guest off here) --
        if bat:
            br.send(Bridge.IN_BATTERY, 41, 0b11, 12000, 8100)   # charging, on power
            time.sleep(4); br.pump()
            alive = qemu.poll() is None
            try:
                cap = con.run(f"cat /sys/class/power_supply/{bat}/capacity /sys/class/power_supply/{bat}/status", 20)
            except (TimeoutError, OSError) as e:
                cap = f"guest gone: {e}"[:160]
            check("battery: live update keeps the guest running (no power-button event)",
                  alive and "reboot: Power down" not in con.buf and "guest gone" not in cap, cap.replace("\n", " "))
            check("battery: live update to 41% Charging", cap.split() == ["41", "Charging"], cap.replace("\n", " "))
            if "guest gone" not in cap:
                ac = con.run("cat /sys/class/power_supply/ADP*/online 2>/dev/null | head -1")
                check("battery: AC adapter online", ac.strip() == "1", ac)
    except (socket.timeout, TimeoutError) as e:
        print("HANG:", repr(e)[:300], flush=True)
        if os.environ.get("QEMU_GDB"):
            child = subprocess.run(["pgrep", "-P", str(qemu.pid)], capture_output=True, text=True).stdout.split()
            if child:
                os.kill(int(child[0]), 2)
                time.sleep(15)
        raise
    finally:
        if nbd:
            nbd.terminate()
        if viewer:
            viewer.terminate()
        qemu.terminate()
        try:
            qemu.wait(20)
        except subprocess.TimeoutExpired:
            qemu.kill()
        failed = [n for n, ok in results if not ok]
        print(f"\n{len(results) - len(failed)}/{len(results)} passed" + (f"; failed: {failed}" if failed else ""))
        if keep or failed:
            print("logs kept in", W)
        else:
            shutil.rmtree(W, ignore_errors=True)
    sys.exit(1 if failed or not results else 0)


def build_nbd_server(out):
    sdk = re.search(r"sdk\.dir=(.*)", open(f"{R}/android/local.properties").read()).group(1).strip()
    ndk = sorted(os.listdir(f"{sdk}/ndk"))[-1]
    cxx = shutil.which("g++")
    cmd = ([cxx, "-pthread"] if cxx else
           [f"{sdk}/ndk/{ndk}/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++", "--target=x86_64-linux-android33", "-static"])
    subprocess.run(cmd + ["-DVMABLE_HOST_TEST", "-std=c++20", "-O2", "-o", out,
                          f"{R}/android/app/src/test-native/usbdisk_test.cpp", f"{R}/android/app/src/main/cpp/usbdisk.cpp"], check=True)


if __name__ == "__main__":
    main()
