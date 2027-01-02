#!/usr/bin/env python3
"""Packs PNGs into a Windows .ico (PNG-compressed entries, read by Windows Vista and later): ico.py out.ico a.png..."""
import struct
import sys


def size(png):
    return struct.unpack(">II", png[16:24])


def main(out, pngs):
    data = [open(p, "rb").read() for p in pngs]
    header = struct.pack("<HHH", 0, 1, len(data))
    offset = 6 + 16 * len(data)
    entries, blobs = b"", b""
    for png in data:
        w, h = size(png)
        entries += struct.pack("<BBBBHHII", w % 256, h % 256, 0, 0, 1, 32, len(png), offset + len(blobs))
        blobs += png
    with open(out, "wb") as f:
        f.write(header + entries + blobs)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2:])
