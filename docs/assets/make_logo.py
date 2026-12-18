#!/usr/bin/env python3
"""Generates the animated pixel logo (stacking pages) as GIFs.

Usage: python3 make_logo.py [output-dir]
Needs Pillow. One GIF per palette is written: tinybase-logo-<palette>.gif
"""
import math
import sys
from pathlib import Path

from PIL import Image

GW, GH = 96, 30
SCALE = 8
FPS = 10
LOOP_SECONDS = 7.0

PALETTES = {
    "midnight": dict(bg="#0f1226", grid="#171c3a", frame="#3de0d0", ink="#e8ecff",
                     acc="#3de0d0", hi="#ffc857", dim="#4a5280"),
    "plum": dict(bg="#1b0f24", grid="#26152f", frame="#ff7a90", ink="#fff0f3",
                 acc="#ff7a90", hi="#ffd166", dim="#6b4a7a"),
    "ice": dict(bg="#eef4f8", grid="#e0eaf1", frame="#0b3d5c", ink="#0b3d5c",
                acc="#1a9aa0", hi="#e8590c", dim="#9db4c4"),
}

FONT = {
    "T": ["11111", "00100", "00100", "00100", "00100", "00100", "00100"],
    "I": ["01110", "00100", "00100", "00100", "00100", "00100", "01110"],
    "N": ["10001", "11001", "10101", "10101", "10011", "10001", "10001"],
    "Y": ["10001", "10001", "01010", "00100", "00100", "00100", "00100"],
    "B": ["11110", "10001", "10001", "11110", "10001", "10001", "11110"],
    "A": ["01110", "10001", "10001", "11111", "10001", "10001", "10001"],
    "S": ["01111", "10000", "10000", "01110", "00001", "00001", "11110"],
    "E": ["11111", "10000", "10000", "11110", "10000", "10000", "11111"],
}


def rgb(h):
    return tuple(int(h[i:i + 2], 16) for i in (1, 3, 5))


class Canvas:
    def __init__(self, pal):
        self.p = {k: rgb(v) for k, v in pal.items()}
        self.img = Image.new("RGB", (GW, GH), self.p["bg"])
        self.px = self.img.load()

    def rect(self, col, x, y, w=1, h=1, min_y=0):
        for yy in range(int(y), int(y) + h):
            if yy < min_y or yy >= GH:
                continue
            for xx in range(int(x), int(x) + w):
                if 0 <= xx < GW:
                    self.px[xx, yy] = self.p[col]


def draw_frame(c):
    for gx in range(3, GW - 3, 6):
        for gy in range(3, GH - 3, 6):
            c.rect("grid", gx, gy)
    c.rect("frame", 1, 1, GW - 2, 1)
    c.rect("frame", 1, GH - 2, GW - 2, 1)
    c.rect("frame", 1, 1, 1, GH - 2)
    c.rect("frame", GW - 2, 1, 1, GH - 2)
    for x, y in ((1, 1), (GW - 2, 1), (1, GH - 2), (GW - 2, GH - 2)):
        c.rect("bg", x, y)
    c.rect("hi", 3, 3, 2, 1)
    c.rect("hi", 3, 3, 1, 2)
    c.rect("hi", GW - 5, GH - 4, 2, 1)
    c.rect("hi", GW - 4, GH - 5, 1, 2)


def glyph(c, ch, ox, oy, col):
    for r, row in enumerate(FONT[ch]):
        for k, bit in enumerate(row):
            if bit == "1":
                c.rect(col, ox + k, oy + r)


def draw_title(c, ox, oy):
    word = "TINYBASE"
    for i, ch in enumerate(word):
        glyph(c, ch, ox + i * 6 + 1, oy + 1, "dim")
    for i, ch in enumerate(word):
        glyph(c, ch, ox + i * 6, oy, "ink")


def draw_strip(c, t):
    lit = int(t * 3) % 9
    for i in range(9):
        col = "hi" if i == lit else ("acc" if i == (lit + 8) % 9 else "dim")
        c.rect(col, 40 + i * 5, 19, 3, 2)


def draw_slab(c, ox, y, col):
    for row in range(4):
        yy = y + row
        if yy < 3:
            continue
        c.rect(col, ox, yy, 16, 1)
        if row == 0:
            c.rect("ink", ox, yy, 16, 1)
        else:
            c.rect("dim", ox + 14, yy, 2, 1)


def draw_pages(c, t):
    k = t % LOOP_SECONDS
    ox = 6
    for i in range(4):
        land = 0.3 + i * 1.2
        if k < land:
            continue
        p = min(1.0, (k - land) / 0.7)
        y = 22 - i * 5 - round((1 - p) ** 2 * 14)
        draw_slab(c, ox, y, "hi" if i == 3 else "acc")
    if 5.0 < k < 6.6 and int(k * 5) % 2 == 0:
        c.rect("ink", ox + 19, 5, 3, 1)
        c.rect("ink", ox + 20, 4, 1, 3)


def render(pal):
    frames = []
    for n in range(int(LOOP_SECONDS * FPS)):
        t = n / FPS
        c = Canvas(pal)
        draw_frame(c)
        draw_pages(c, t)
        draw_title(c, 40, 8)
        draw_strip(c, t)
        frames.append(c.img.resize((GW * SCALE, GH * SCALE), Image.NEAREST))
    return frames


def main():
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parent
    out.mkdir(parents=True, exist_ok=True)
    for name, pal in PALETTES.items():
        frames = render(pal)
        pq = [f.convert("P", palette=Image.ADAPTIVE, colors=16) for f in frames]
        path = out / f"tinybase-logo-{name}.gif"
        pq[0].save(path, save_all=True, append_images=pq[1:],
                   duration=int(1000 / FPS), loop=0, optimize=True, disposal=1)
        print(path, path.stat().st_size // 1024, "KiB")


if __name__ == "__main__":
    main()
