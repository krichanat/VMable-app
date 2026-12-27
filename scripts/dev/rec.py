#!/usr/bin/env python3
"""rec.py FILE.mp4: how even is a recording that rec.sh made? Reads the page's counter from every picture, and the tone."""
import subprocess, sys, json, array, math, collections
f = sys.argv[1]
i = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_streams", "-show_format", "-of", "json", f]))
v = next(s for s in i["streams"] if s["codec_type"] == "video")
print(v["codec_name"], v.get("profile"), v["width"], v["height"], v["avg_frame_rate"], v.get("color_space"), v.get("color_range"),
      f'{float(i["format"]["duration"]):.1f} s, {int(i["format"]["bit_rate"]) // 1000} kbit/s')
W = 160
raw = subprocess.check_output(["ffmpeg", "-v", "error", "-i", f, "-vf", f"scale={W}:100:flags=area,format=gray", "-fps_mode", "passthrough", "-f", "rawvideo", "-"])
n = [sum((raw[k * W * 100 + 50 * W + b * 10 + 5] > 128) << b for b in range(16)) for k in range(len(raw) // (W * 100))]
# only while the page is what is on the screen: OBS asks something at the end
end = next((k for k in range(len(n) - 60, 0, -1) if len(set(n[k:k + 60])) > 20), len(n))
n = n[:end]
steps = [b - a for a, b in zip(n, n[1:]) if 0 <= b - a < 2000]
print(len(n), "pictures;", sum(s == 0 for s in steps), "the same as the one before; longest standstill",
      max((len(list(g)) for z, g in __import__("itertools").groupby(steps, lambda s: s == 0) if z), default=0),
      "; steps:", dict(sorted(collections.Counter(steps).items())))
a = array.array("f"); a.frombytes(subprocess.check_output(["ffmpeg", "-v", "error", "-i", f, "-map", "0:a:0", "-ac", "1", "-ar", "48000", "-f", "f32le", "-"]))
# A 440 Hz tone obeys x[n+1] = 2 cos(w) x[n] - x[n-1]; where it does not, something is missing
w = 2 * math.cos(2 * math.pi * 440 / 48000); top = max(map(abs, a), default=0) or 1
bad = [k for k in range(1, len(a) - 1) if abs(a[k + 1] - w * a[k] + a[k - 1]) > top * .02]
bad = [k for k in bad if k < end * 800]
runs = [k for j, k in enumerate(bad) if j == 0 or k - bad[j - 1] > 480]
quiet = r = 0
for x in a[48000:end * 800]:
    r = r + 1 if abs(x) < top * .002 else 0
    quiet = max(quiet, r)
print(f"sound: {len(a) / 48000:.1f} s, level {top:.3f}, {len(runs)} breaks at", [round(k / 48000, 1) for k in runs[:12]], f"longest silence {quiet / 48:.0f} ms")
if "-v" in sys.argv:        # where it stood still
    k = 0
    for z, g in __import__("itertools").groupby([b - a for a, b in zip(n, n[1:])], lambda s: s == 0):
        c = len(list(g)); k += c
        if z and c > 3: print(f"  {(k - c) / 60:.2f} s: {c} pictures")
