# A grabbing popup whose first commit is still waiting when the program takes the popup away again.
import array, mmap, os, select, socket, struct, sys, time
from gi.repository import Gio, GLib
bus = Gio.bus_get_sync(Gio.BusType.SESSION)
RD = 'org.gnome.Mutter.RemoteDesktop'
call = lambda path, iface, name, args=None: bus.call_sync(RD, path, iface, name, args, None, 0, 5000, None)
ses, = call('/org/gnome/Mutter/RemoteDesktop', RD, 'CreateSession').unpack()
call(ses, RD + '.Session', 'Start')
def key(code, down): call(ses, RD + '.Session', 'NotifyKeyboardKeycode', GLib.Variant('(ub)', (code, down)))
def tap(code): key(code, True); key(code, False)

tap(42); time.sleep(1)
s = socket.socket(socket.AF_UNIX); s.connect(os.environ['XDG_RUNTIME_DIR'] + '/' + os.environ['WAYLAND_DISPLAY'])
HELD = len(sys.argv) > 2
nid, buf, globals_, names = 1, b'', {}, {}
state = dict(serial=0, enter=False, configured={}, done=False, error=None, synced=set())
def new(kind):
    global nid; nid += 1; names[nid] = kind; return nid
def st(t): b = t.encode() + b'\0'; return struct.pack('<I', len(b)) + b + b'\0' * (-len(b) % 4)
def send(obj, op, *a, fd=None):
    body = b''.join(x if isinstance(x, bytes) else struct.pack('<i' if x < 0 else '<I', x) for x in a)
    m = struct.pack('<II', obj, (len(body) + 8) << 16 | op) + body
    s.sendmsg([m], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array('i', [fd]))] if fd is not None else [])
def pump(t):
    global buf
    end = time.time() + t
    while (left := end - time.time()) > 0:
        if not select.select([s], [], [], left)[0]: return
        d, *_ = s.recvmsg(65536, 1024)
        if not d: raise SystemExit('RESULT: the compositor is gone')
        buf += d
        while len(buf) >= 8 and len(buf) >= (n := struct.unpack_from('<I', buf, 4)[0] >> 16):
            obj, op = struct.unpack_from('<II', buf); op &= 0xffff; b, buf = buf[8:n], buf[n:]
            k = names.get(obj)
            if k == 'registry' and op == 0:
                name, l = struct.unpack_from('<II', b); globals_[b[8:8 + l - 1].decode()] = name
            elif obj == 1 and op == 0: state['error'] = b[8:]; print('protocol error', b); 
            elif k == 'sync': state['synced'].add(obj)
            elif k == 'keyboard' and op == 1: state['enter'] = True
            elif k == 'keyboard' and op == 3 and struct.unpack_from('<IIII', b)[3]: state['serial'] = struct.unpack_from('<I', b)[0]
            elif k == 'xdg_surface' and op == 0:
                send(obj, 4, struct.unpack('<I', b)[0]); state['configured'][obj] = True
            elif k == 'wm' and op == 0: send(obj, 3, struct.unpack('<I', b)[0])
            elif k == 'popup': print('popup event', op)
def sync(): i = new('sync'); send(1, 0, i); t = time.time(); 
names[1] = 'display'
reg = new('registry'); send(1, 1, reg); pump(.5)
def bind(i, v, kind): o = new(kind); send(reg, 0, globals_[i], st(i), v, o); return o
comp, shm, wm, seat, timing = bind('wl_compositor', 4, 'c'), bind('wl_shm', 1, 'shm'), bind('xdg_wm_base', 1, 'wm'), bind('wl_seat', 5, 'seat'), bind('wp_commit_timing_manager_v1', 1, 't')
kb = new('keyboard'); send(seat, 1, kb)
W, H = 400, 300; fd = os.memfd_create('b'); os.ftruncate(fd, W * H * 4)
pool = new('pool'); send(shm, 0, pool, W * H * 4, fd=fd)
pic = new('buffer'); send(pool, 0, pic, 0, W, H, W * 4, 1)
top = new('surface'); send(comp, 0, top); xs = new('xdg_surface'); send(wm, 2, xs, top); tl = new('toplevel'); send(xs, 1, tl); send(tl, 3, st('test')); send(top, 6)
while xs not in state['configured']: pump(.1)
def draw(): send(top, 1, pic, 0, 0); send(top, 2, 0, 0, W, H); send(top, 6)
draw(); pump(1)
for _ in range(6):
    if state['enter']: break
    tap(1); pump(1); draw()
print('has the keyboard:', state['enter'])
tap(30); pump(.4); print('serial', state['serial'])
def popup(kill, late, held=False):
    key(30, True); pump(.2)
    if not held: key(30, False); pump(.1)
    pos = new('pos'); send(wm, 1, pos); send(pos, 1, 100, 100); send(pos, 2, 10, 10, 10, 10)
    p = new('surface'); send(comp, 0, p); x = new('xdg_surface'); send(wm, 2, x, p); q = new('popup'); send(x, 2, q, xs, pos)
    send(q, 1, seat, state['serial'])
    if late:
        t = state.get('t') or new('timer')
        if 't' not in state: send(timing, 1, t, top); state['t'] = t
        at = time.clock_gettime(time.CLOCK_MONOTONIC) + .4
        send(t, 0, 0, int(at), int(at % 1 * 1e9)); send(top, 1, pic, 0, 0); send(top, 2, 0, 0, W, H); send(top, 6)
    send(p, 6)
    if not kill: pump(.3); send(p, 1, pic, 0, 0); send(p, 6); pump(.5)
    send(q, 0); send(x, 0); send(p, 0); names[x] = 'gone'
    for _ in range(12): draw(); pump(.1)
    if held: key(30, False); pump(.2)
popup(False, False); print('an ordinary popup went well')
for i in range(int(sys.argv[1])):
    popup(True, True, HELD); print('taken away early', i + 1, flush=True)
popup(False, False); tap(30); pump(.5); print('an ordinary popup afterwards went well, serial', state['serial'])
print('RESULT: still alive' if state['error'] is None else 'RESULT: protocol error')
