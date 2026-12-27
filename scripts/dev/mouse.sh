#!/bin/bash
# A mouse that is not there, through Android's own test command (uinput):  scripts/dev/mouse.sh DX,DY  click  wait:MS  DX,DY ...
# Long ways are cut into steps of 20.
python3 - "$@" <<'P' | "${ADB:-$("$(dirname "$(readlink -f "$0")")/../sdk" platform-tools/adb)}" shell uinput - 2>&1 | grep -v '^$'
import json,sys
out=lambda **k: print(json.dumps({"id":1,**k}))
out(command="register",name="VMable test mouse",vid=0x1234,pid=0x5678,bus="usb",configuration=[{"type":100,"data":[1,2]},{"type":101,"data":[272,273,274]},{"type":102,"data":[0,1,8]}])
out(command="delay",duration=1500)
for a in sys.argv[1:]:
    if a=="click":
        for v in (1,0): out(command="inject",events=[1,272,v,0,0,0]); out(command="delay",duration=60)
    elif a.startswith("wait:"): out(command="delay",duration=int(a[5:]))
    else:
        x,y=map(int,a.split(",")); n=max(1,max(abs(x),abs(y))//20)
        for i in range(n):
            out(command="inject",events=[2,0,x*(i+1)//n-x*i//n,2,1,y*(i+1)//n-y*i//n,0,0,0]); out(command="delay",duration=8)
out(command="delay",duration=500)
P
