#!/usr/bin/env python3
"""Stands in for the app's cameras (cpp/camera.cpp), to test vmable-camera without it: fakecam.py SOCKET [QUARTER TURNS]. Draws a moving bar.
A number on its input is a shape for the camera that is on, as in vmable-camera.h: 0 16:9, 1 4:3, 2 21:9, 3 1:1."""
import array, mmap, os, select, socket, struct, sys, time
CAMERA, ABOUT, START, STOP, BUFFER, GONE, FREE, PICTURE, MISSED, RESHAPE = range(1, 11)
TURN = int(sys.argv[2]) if len(sys.argv) > 2 else 0
SIZES = [(1920, 1080, 0), (1280, 720, 0), (640, 480, 1), (1440, 1080, 1), (1920, 824, 2), (1080, 1080, 3)]

class Camera:
    def __init__(self, s):
        self.s, self.front, self.size, self.memory, self.free, self.n, self.missed = s, None, None, {}, [], 0, 0
    def say(self, what): print(f"{time.monotonic():.2f} {'front' if self.front else 'back'}: {what}", flush=True)
    def hear(self):
        data, with_, _, _ = self.s.recvmsg(4096, 256)
        if not data: self.say(f"gone after {self.n} pictures, {self.missed} missed"); return False
        kind, value = struct.unpack("II", data[:8])
        if kind == CAMERA:
            if value > 2: return False          # the front one, the back one and a wide one
            self.front = value == 0
            sizes = [x for one in SIZES for x in one] + [0] * 3 * (8 - len(SIZES))
            self.s.send(struct.pack("II3I24I", ABOUT, len(SIZES), self.front, 1 if value == 2 else 0, 16 if value == 2 else 26, *sizes))
        elif kind == START: self.size = value >> 16, value & 0xffff; self.say(f"start {self.size}, {len(self.memory)} buffers")
        elif kind == STOP: self.say(f"stop after {self.n} pictures, {self.missed} missed"); self.size = None
        elif kind == BUFFER:
            fd = array.array("i", with_[0][2])[0]
            self.memory[value] = mmap.mmap(fd, os.fstat(fd).st_size); os.close(fd)
        elif kind == GONE: self.memory.pop(value).close(); self.free = [f for f in self.free if f != value]
        elif kind == FREE: self.free.append(value)
        return True
    def draw(self):
        if not self.size: return
        if not self.free: self.missed += 1; self.s.send(struct.pack("II", MISSED, 0)); return
        i, (w, h) = self.free.pop(0), self.size
        m, bar = self.memory[i], self.n * 8 % w
        line = bytearray((16 + x * 219 // w) for x in range(w)); line[bar:bar + 32] = b"\xeb" * len(line[bar:bar + 32])
        m[0:w * h] = bytes(line) * h
        m[w * h:w * h * 3 // 2] = (bytes((90, 200)) if self.front else bytes((200, 90))) * (w * h // 4)
        self.n += 1
        self.s.send(struct.pack("IIIIQ", PICTURE, i, TURN, 0, time.monotonic_ns()))

path = sys.argv[1]
if os.path.exists(path): os.unlink(path)
door = socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET); door.bind(path); door.listen(4)
all_, due, orders = {}, time.monotonic(), [sys.stdin]
while True:
    ready = select.select([door, *all_, *orders], [], [], max(0, due - time.monotonic()))[0]
    for s in ready:
        if s is sys.stdin:
            line = s.readline()
            if not line: orders = []
            elif all_: (next((c for c in all_.values() if c.size), None) or next(iter(all_.values()))).s.send(struct.pack("II", RESHAPE, int(line)))
        elif s is door: c, _ = door.accept(); all_[c] = Camera(c)
        elif not all_[s].hear(): all_.pop(s).s.close()
    if time.monotonic() >= due:
        due += 1 / 30
        for c in all_.values(): c.draw()
