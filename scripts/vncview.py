#!/usr/bin/env python3
"""Minimal VNC viewer (Tk, no extra packages) for the PC-side QEMU VMs.
Usage: scripts/vncview.py [host] [port]   (default 127.0.0.1 5907)
Mouse + keyboard are forwarded (usb-tablet = absolute pointer)."""
import socket, struct, sys, threading, tkinter as tk

HOST = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 5907


def recvn(s, n):
    b = bytearray()
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise ConnectionError("closed")
        b += c
    return bytes(b)


s = socket.create_connection((HOST, PORT))
recvn(s, 12); s.sendall(b"RFB 003.008\n")
n = recvn(s, 1)[0]; types = recvn(s, n)
if 1 not in types:
    sys.exit("server needs auth")
s.sendall(b"\x01"); recvn(s, 4)              # SecurityResult
s.sendall(b"\x01")                            # shared
W, H = struct.unpack(">HH", recvn(s, 4)); recvn(s, 16)
name = recvn(s, struct.unpack(">I", recvn(s, 4))[0]).decode(errors="replace")
# 32bpp little-endian BGRX
s.sendall(struct.pack(">BxxxBBBBHHHBBBxxx", 0, 32, 24, 0, 1, 255, 255, 255, 16, 8, 0))
s.sendall(struct.pack(">BxH", 2, 2) + struct.pack(">ii", 0, -223))  # Raw + DesktopSize
lock = threading.Lock()

root = tk.Tk(); root.title(f"VMable — {name}")
img = tk.PhotoImage(width=W, height=H)
lbl = tk.Label(root, image=img, bd=0, cursor="crosshair"); lbl.pack()
pending = []


def req(incr=1):
    with lock:
        s.sendall(struct.pack(">BBHHHH", 3, incr, 0, 0, W, H))


def reader():
    global W, H
    req(0)
    while True:
        t = recvn(s, 1)[0]
        if t == 0:
            recvn(s, 1); nr = struct.unpack(">H", recvn(s, 2))[0]
            for _ in range(nr):
                x, y, w, h, enc = struct.unpack(">HHHHi", recvn(s, 12))
                if enc == -223:
                    W, H = w, h; pending.append(("size", w, h)); continue
                data = recvn(s, w * h * 4)
                pending.append(("rect", x, y, w, h, data))
            req(1)
        elif t == 2:
            pass
        elif t == 3:
            recvn(s, 3); recvn(s, struct.unpack(">I", recvn(s, 4))[0])
        elif t == 1:
            recvn(s, 3); nc = struct.unpack(">H", recvn(s, 2))[0]; recvn(s, nc * 6)


def pump():
    global img
    while pending:
        p = pending.pop(0)
        if p[0] == "size":
            img = tk.PhotoImage(width=p[1], height=p[2]); lbl.configure(image=img); continue
        _, x, y, w, h, d = p
        rows = []
        for r in range(h):
            row = d[r * w * 4:(r + 1) * w * 4]
            rows.append("{" + " ".join("#%02x%02x%02x" % (row[i + 2], row[i + 1], row[i]) for i in range(0, w * 4, 4)) + "}")
        img.put(" ".join(rows), to=(x, y))
    root.after(30, pump)


buttons = 0


def ptr(e, mask=None):
    global buttons
    if mask is not None:
        buttons = mask
    with lock:
        s.sendall(struct.pack(">BBHH", 5, buttons, max(0, e.x), max(0, e.y)))


bm = {1: 1, 2: 2, 3: 4}
lbl.bind("<Motion>", ptr)
for b in (1, 2, 3):
    lbl.bind(f"<ButtonPress-{b}>", lambda e, b=b: ptr(e, buttons | bm[b]))
    lbl.bind(f"<ButtonRelease-{b}>", lambda e, b=b: ptr(e, buttons & ~bm[b]))
    lbl.bind(f"<B{b}-Motion>", ptr)
lbl.bind("<Button-4>", lambda e: (ptr(e, buttons | 8), ptr(e, buttons & ~8)))
lbl.bind("<Button-5>", lambda e: (ptr(e, buttons | 16), ptr(e, buttons & ~16)))


def key(e, down):
    if e.keysym_num:
        with lock:
            s.sendall(struct.pack(">BBxxI", 4, down, e.keysym_num))


root.bind("<KeyPress>", lambda e: key(e, 1))
root.bind("<KeyRelease>", lambda e: key(e, 0))
threading.Thread(target=reader, daemon=True).start()
root.after(30, pump)
root.mainloop()
