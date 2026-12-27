#!/usr/bin/env python3
"""mouse.py STEPS...: a mouse and a keyboard for the tablet, made with Android's own test tool `uinput`. They are there while this runs.
  move=DX,DY  (counts)   wheel=N   click=left|right|side   down=left  up=left   key=NAME[+NAME...]   type=text   wait=MS"""
import json, os, subprocess, sys
ADB = os.environ.get("ADB") or subprocess.check_output([os.path.join(os.path.dirname(os.path.realpath(__file__)), "../sdk"), "platform-tools/adb"], text=True).strip()
KEYS = dict(esc=1, tab=15, enter=28, ctrl=29, shift=42, alt=56, space=57, super=125, left=105, right=106, up=103, down=108, print=99, slash=53, dot=52, minus=12)
for row, first in (('1234567890', 2), ('qwertyuiop', 16), ('asdfghjkl', 30), ('zxcvbnm', 44)):
    KEYS.update({c: first + i for i, c in enumerate(row)})
KEYS[' '] = 57
BUTTONS = dict(left=272, right=273, middle=274, side=275, extra=276)
MOUSE, BOARD = 1, 2
out = [
    dict(id=MOUSE, command='register', name='VMable test mouse', vid=0x18d1, pid=0x5001, bus='usb', port='usb:1',
         configuration=[dict(type=100, data=[1, 2]), dict(type=101, data=list(BUTTONS.values())), dict(type=102, data=[0, 1, 8])]),
    dict(id=BOARD, command='register', name='VMable test keyboard', vid=0x18d1, pid=0x5002, bus='usb', port='usb:2',
         configuration=[dict(type=100, data=[1]), dict(type=101, data=list(range(1, 128)))]),
]
def wait(ms):
    for d in (MOUSE, BOARD): out.append(dict(id=d, command='delay', duration=ms))
def send(dev, *events):
    out.append(dict(id=dev, command='inject', events=[n for e in events + ((0, 0, 0),) for n in e]))
def keys(names):
    for k in names: send(BOARD, (1, KEYS[k], 1)); wait(20)
    for k in reversed(names): send(BOARD, (1, KEYS[k], 0)); wait(20)
wait(1200)      # until Android knows them
for step in sys.argv[1:]:
    what, _, arg = step.partition('=')
    if what == 'move':
        dx, dy = (int(n) for n in arg.split(','))
        n = max(1, max(abs(dx), abs(dy)) // 8)
        for i in range(n):
            send(MOUSE, (2, 0, dx * (i + 1) // n - dx * i // n), (2, 1, dy * (i + 1) // n - dy * i // n)); wait(8)
    elif what == 'wheel': send(MOUSE, (2, 8, int(arg)))
    elif what in ('click', 'down', 'up'):
        if what != 'up': send(MOUSE, (1, BUTTONS[arg], 1)); wait(40)
        if what != 'down': send(MOUSE, (1, BUTTONS[arg], 0))
    elif what == 'key': keys(arg.split('+'))
    elif what == 'type':
        for c in arg: keys([c])
    elif what == 'wait': wait(int(arg))
    else: sys.exit('unknown step: ' + step)
wait(400)
r = subprocess.run([ADB, 'shell', 'uinput', '-'], input='\n'.join(map(json.dumps, out)) + '\n', text=True, capture_output=True, timeout=60)
print((r.stdout + r.stderr).strip()[-600:])
