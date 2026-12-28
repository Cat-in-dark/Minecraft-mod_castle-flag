#!/usr/bin/env python3
"""Generates the 16x16 flag textures used by the mod.

Pure stdlib (no Pillow needed): writes RGBA PNGs directly.
Run from the repository root:  python3 tools/generate_textures.py
The resulting PNGs are committed under src/main/resources/assets/castleflag/textures/block/.
"""

import os
import struct
import zlib

SIZE = 16
OUT_DIR = os.path.join(os.path.dirname(__file__), "..", "src", "main", "resources",
                       "assets", "castleflag", "textures", "block")


def write_png(path, pixels):
    """pixels: list of rows, each row a list of SIZE (r, g, b, a) tuples."""
    def chunk(tag, data):
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    raw = b""
    for row in pixels:
        raw += b"\x00"  # filter type: none
        for (r, g, b, a) in row:
            raw += bytes((r, g, b, a))
    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", SIZE, SIZE, 8, 6, 0, 0, 0))  # 8-bit RGBA
    png += chunk(b"IDAT", zlib.compress(raw))
    png += chunk(b"IEND", b"")
    with open(path, "wb") as fh:
        fh.write(png)
    print("wrote", path)


def canvas(color):
    return [[color] * SIZE for _ in range(SIZE)]


def rect(px, x0, y0, x1, y1, color):
    """Fill inclusive rectangle (x0..x1, y0..y1)."""
    for y in range(y0, y1 + 1):
        for x in range(x0, x1 + 1):
            px[y][x] = color


def pole_texture():
    px = canvas((122, 82, 48, 255))            # wood brown
    rect(px, 3, 0, 4, 15, (150, 105, 62, 255))  # light stripe
    rect(px, 12, 0, 13, 15, (94, 60, 34, 255))  # dark stripe
    rect(px, 0, 4, 15, 4, (84, 55, 30, 255))    # rope bands
    rect(px, 0, 11, 15, 11, (84, 55, 30, 255))
    return px


def cloth_texture(field, border, emblem):
    px = canvas(field)
    # 2px frame
    rect(px, 0, 0, 15, 1, border)
    rect(px, 0, 14, 15, 15, border)
    rect(px, 0, 0, 1, 15, border)
    rect(px, 14, 0, 15, 15, border)
    # castle tower emblem, centered
    rect(px, 6, 8, 9, 14, emblem)          # tower body
    rect(px, 6, 6, 6, 7, emblem)           # left merlon
    rect(px, 9, 6, 9, 7, emblem)           # right merlon
    rect(px, 7, 12, 8, 14, field)          # door cutout
    px[10][7] = field                      # window cutout
    px[10][8] = field
    return px


def solid(color):
    return canvas(color)


TEXTURES = {
    "flag_pole.png": pole_texture(),
    #                 field            border           emblem
    "flag_neutral.png": cloth_texture((207, 211, 216, 255), (90, 96, 104, 255), (60, 65, 72, 255)),
    "flag_team1.png": cloth_texture((176, 46, 46, 255), (110, 27, 27, 255), (242, 237, 224, 255)),
    "flag_team2.png": cloth_texture((46, 95, 176, 255), (27, 58, 110, 255), (242, 237, 224, 255)),
    "flag_neutral_edge.png": solid((138, 144, 153, 255)),
    "flag_team1_edge.png": solid((140, 36, 36, 255)),
    "flag_team2_edge.png": solid((39, 79, 143, 255)),
}


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    for name, pixels in TEXTURES.items():
        write_png(os.path.join(OUT_DIR, name), pixels)


if __name__ == "__main__":
    main()
