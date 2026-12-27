#!/usr/bin/env python3
"""Tiny QMP client: qmp.py SOCK screendump OUT.png | qmp.py SOCK cmd '{"execute":...}' | qmp.py SOCK key ret"""
import json, socket, sys


def session(path):
    s = socket.socket(socket.AF_UNIX)
    s.connect(path)
    f = s.makefile("rw")
    json.loads(f.readline())
    f.write(json.dumps({"execute": "qmp_capabilities"}) + "\n"); f.flush()
    f.readline()
    return s, f


def call(f, obj):
    f.write(json.dumps(obj) + "\n"); f.flush()
    while True:
        r = json.loads(f.readline())
        if "event" not in r:
            return r


if __name__ == "__main__":
    sock, op = sys.argv[1], sys.argv[2]
    _, f = session(sock)
    if op == "screendump":
        print(call(f, {"execute": "screendump", "arguments": {"filename": sys.argv[3], "format": "png"}}))
    elif op == "key":
        keys = [{"type": "qcode", "data": k} for k in sys.argv[3].split("+")]
        print(call(f, {"execute": "send-key", "arguments": {"keys": keys}}))
    else:
        print(call(f, json.loads(sys.argv[3])))
