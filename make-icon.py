#!/usr/bin/env python3
"""Draws the Majic Tile launcher icon (no external libraries) into res/mipmap-*/."""
import os, struct, zlib, math

SS = 4  # supersampling factor

def lerp(a, b, t):
    return tuple(int(round(a[i] + (b[i] - a[i]) * t)) for i in range(3))

def sdf_round_rect(px, py, cx, cy, hw, hh, r):
    qx = abs(px - cx) - (hw - r)
    qy = abs(py - cy) - (hh - r)
    ax = max(qx, 0.0); ay = max(qy, 0.0)
    return math.hypot(ax, ay) + min(max(qx, qy), 0.0) - r

def sdf_circle(px, py, cx, cy, r):
    return math.hypot(px - cx, py - cy) - r

def sparkle(px, py, cx, cy, r):
    # four-point star: |dx|^0.6 + |dy|^0.6 <= r^0.6
    dx = abs(px - cx) / r
    dy = abs(py - cy) / r
    return (dx ** 0.55 + dy ** 0.55) <= 1.0

def render(size):
    W = size * SS
    img = [[(0, 0, 0, 0)] * W for _ in range(W)]
    bg_top = (0x12, 0x18, 0x22)
    bg_bot = (0x0B, 0x0F, 0x15)
    tl_a = (0x4A, 0xF0, 0xC0)
    tl_b = (0x0C, 0xA8, 0x88)
    hole = (0x0B, 0x12, 0x19)
    cx = cy = W / 2.0
    for y in range(W):
        t_bg = y / (W - 1)
        bg = lerp(bg_top, bg_bot, t_bg)
        for x in range(W):
            # background: rounded square covering the canvas
            d = sdf_round_rect(x + 0.5, y + 0.5, cx, cy, W / 2.0 - 1, W / 2.0 - 1, W * 0.22)
            if d > 0:
                continue
            col = bg
            # tile body
            ts = W * 0.30           # half size of the tile
            dt = sdf_round_rect(x + 0.5, y + 0.5, cx, cy + W * 0.015, ts, ts, ts * 0.30)
            if dt <= 0:
                g = (x / (W - 1) + y / (W - 1)) / 2.0
                col = lerp(tl_a, tl_b, g)
                # hole
                dh = sdf_circle(x + 0.5, y + 0.5, cx, cy + W * 0.015, W * 0.105)
                if dh <= 0:
                    col = hole
            # sparkle, top right
            if sparkle(x + 0.5, y + 0.5, W * 0.735, W * 0.265, W * 0.105):
                col = (0xFF, 0xFF, 0xFF)
            img[y][x] = (col[0], col[1], col[2], 255)
    # downsample
    out = []
    for y in range(size):
        row = []
        for x in range(size):
            rs = gs = bs = 0
            for dy in range(SS):
                for dx in range(SS):
                    p = img[y * SS + dy][x * SS + dx]
                    rs += p[0]; gs += p[1]; bs += p[2]
            n = SS * SS
            row.append((rs // n, gs // n, bs // n, 255))
        out.append(row)
    return out

def write_png(path, pixels):
    h = len(pixels); w = len(pixels[0])
    raw = bytearray()
    for row in pixels:
        raw.append(0)
        for p in row:
            raw.extend(p)
    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(bytes(raw), 9))
    png += chunk(b"IEND", b"")
    open(path, "wb").write(png)

here = os.path.dirname(os.path.abspath(__file__))
for folder, px in [("mdpi", 48), ("hdpi", 72), ("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)]:
    d = os.path.join(here, "res", "mipmap-" + folder)
    os.makedirs(d, exist_ok=True)
    write_png(os.path.join(d, "ic_launcher.png"), render(px))
    print("wrote", d)
