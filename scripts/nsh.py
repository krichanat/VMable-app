#!/usr/bin/env python3
"""Run a shell command inside the VMable app's own sandbox on the tablet (debug builds only).

usage: nsh.py 'command'            # exit code is the command's
       nsh.py -i 'command' < file  # also send stdin (e.g. a tar stream)
Uses the DevShellReceiver in the debug APK. $NLIB is the native library dir, $FILES the files dir.
"""
import os, re, socket, struct, subprocess, sys, threading, time

ADB = os.environ.get("ADB") or subprocess.check_output([os.path.join(os.path.dirname(os.path.realpath(__file__)), "sdk"), "platform-tools/adb"], text=True).strip()
PORT = int(os.environ.get("NSH_PORT", "5599"))
PKG = "com.vmable.dev"


def adb(*a):
    return subprocess.run([ADB, *a], stdin=subprocess.DEVNULL, capture_output=True, text=True)     # adb would eat our stdin


def connect():
    s = socket.create_connection(("127.0.0.1", PORT), timeout=10)
    s.settimeout(None)
    return s


def wake():
    # Only a dead app is started: a live one would get its first screen on top of the desktop.
    if not adb("shell", "pidof", PKG).stdout.strip():
        adb("shell", "am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", f"{PKG}/.MainActivity")
        time.sleep(2)
    adb("shell", "am", "broadcast", "-a", "com.vmable.dev.DEV_SHELL", "-n", f"{PKG}/.debug.DevShellReceiver")
    time.sleep(1)


def main():
    args = sys.argv[1:]
    stdin = args and args[0] == "-i"
    if stdin:
        args = args[1:]
    cmd = " ".join(args).encode()
    adb("forward", f"tcp:{PORT}", "localabstract:vmable-dev")
    seen = []       # what was read from stdin so far: a dropped connection needs it again
    feeder = None
    for attempt in range(3):
        if feeder:
            feeder.join(5)
        s = connect()
        try:
            s.settimeout(4)
            hello = s.recv(7)
        except OSError:
            hello = b""
        if hello != b"vmable\n":
            wake()          # not running, or frozen in the background
            continue
        s.settimeout(None)
        try:
            s.sendall(struct.pack(">I", len(cmd)) + cmd)
        except OSError:
            pass
        def feed(s=s):
            try:
                for b in list(seen):
                    s.sendall(struct.pack(">I", len(b)) + b)
                while stdin and (b := sys.stdin.buffer.read(1 << 18)):
                    seen.append(b)
                    s.sendall(struct.pack(">I", len(b)) + b)
                s.sendall(struct.pack(">I", 0))
            except OSError:
                pass
        feeder = threading.Thread(target=feed, daemon=True)
        feeder.start()
        tail, got = b"", False
        while True:
            try:
                b = s.recv(1 << 16)
            except OSError:
                b = b""
            if not b:
                break
            got = True
            tail += b
            if len(tail) > 64:
                sys.stdout.buffer.write(tail[:-64]); sys.stdout.buffer.flush()
                tail = tail[-64:]
        m = re.search(rb"\n__exit:(-?\d+)\n$", tail)
        if m:
            sys.stdout.buffer.write(tail[:m.start()]); sys.stdout.buffer.flush()
            return int(m.group(1)) & 255
        if got:
            sys.stdout.buffer.write(tail)
            print("\n[nsh: connection dropped]", file=sys.stderr)
            return 255
    print("nsh: the app did not answer", file=sys.stderr)
    return 254


sys.exit(main())
