#!/usr/bin/python3
"""The pictures of the "Customize" page, drawn from the themes themselves: look-pictures.py FOLDER, where FOLDER is a ~/.local/share/icons into
which vmable-look has put them all. Needs Pillow and GNOME's own reader of SVG. Writes android/app/src/main/res/drawable-nodpi/look_*.webp."""
import struct, sys
from pathlib import Path

import gi
gi.require_version("GdkPixbuf", "2.0")
from gi.repository import GdkPixbuf
from PIL import Image

WIDTH, HEIGHT, SIZE = 640, 160, 88
OUT = Path(__file__).resolve().parent.parent / "android/app/src/main/res/drawable-nodpi"
POINTERS = {"default_pointer": "/usr/share/icons/Adwaita", "bibata_ice": "Bibata-Modern-Ice", "bibata_classic": "Bibata-Modern-Classic", "bibata_amber": "Bibata-Modern-Amber",
            "macos": "macOS", "whitesur_pointer": "WhiteSur-cursors", "fuchsia": "Fuchsia", "breezex": "BreezeX-Dark", "phinger": "phinger-cursors-light",
            "catppuccin": "catppuccin-mocha-mauve-cursors"}
ICONS = {"default_icons": "/usr/share/icons/Yaru", "colloid": "Colloid", "papirus": "Papirus", "whitesur": "WhiteSur", "mactahoe": "MacTahoe", "fluent": "Fluent"}


def pointer(file):
    """The first picture of the largest size up to SIZE, or the smallest above it. The format: man Xcursor."""
    b = file.read_bytes()
    n = struct.unpack_from("<I", b, 12)[0]
    pictures = [(size, at) for kind, size, at in (struct.unpack_from("<III", b, 16 + 12 * i) for i in range(n)) if kind == 0xfffd0002]
    size, at = min(pictures, key=lambda p: (abs(p[0] - SIZE), p[1]))
    w, h = struct.unpack_from("<II", b, at + 16)
    im = Image.frombuffer("RGBa", (w, h), b[at + 36:at + 36 + 4 * w * h], "raw", "BGRa", 0, 1).convert("RGBA")
    im = im.crop(im.getbbox())
    return im if size >= SIZE * 0.7 else im.resize((im.width * SIZE // size, im.height * SIZE // size), Image.LANCZOS)      # WhiteSur has no larger ones


def icon(theme, *names):
    for name in names:
        found = [f for f in theme.glob(f"**/{name}.svg", recurse_symlinks=True) if not {"16", "22", "24", "symbolic"} & set(f.relative_to(theme).parts)]
        png = [f for f in theme.glob(f"**/{name}.png", recurse_symlinks=True)]
        if found:
            b = GdkPixbuf.Pixbuf.new_from_file_at_size(str(sorted(found)[-1]), SIZE, SIZE)
            return Image.frombuffer("RGBA", (b.get_width(), b.get_height()), b.get_pixels(), "raw", "RGBA", b.get_rowstride(), 1).copy()
        if png:
            return max((Image.open(f).convert("RGBA") for f in png), key=lambda i: i.width).resize((SIZE, SIZE), Image.LANCZOS)
    raise SystemExit(f"{theme}: none of {names}")


def row(name, pictures):
    im = Image.new("RGBA", (WIDTH, HEIGHT))
    for i, p in enumerate(pictures):
        if max(p.size) > SIZE:
            p.thumbnail((SIZE, SIZE), Image.LANCZOS)
        im.alpha_composite(p, (round(WIDTH * (i + 0.5) / len(pictures) - p.width / 2), (HEIGHT - p.height) // 2))
    im.save(OUT / f"look_{name}.webp", lossless=True, method=6)


root = Path(sys.argv[1])
OUT.mkdir(parents=True, exist_ok=True)
for name, t in POINTERS.items():
    row(name, [pointer(root / t / "cursors" / c) for c in ("default", "pointer", "text", "grab", "wait")])
for name, t in ICONS.items():
    row(name, [icon(root / t, *n) for n in (("folder",), ("org.gnome.Nautilus", "system-file-manager", "filemanager-app"), ("org.gnome.Settings", "preferences-system"),
                                            ("org.gnome.TextEditor", "accessories-text-editor"), ("org.gnome.Calculator", "accessories-calculator"))])
