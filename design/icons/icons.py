#!/usr/bin/env python3
"""The Benchyard icon family, drawn once and written out for every build that shows one.

Each icon is a tile (background colour, the faint Blueprint grid, corner ticks) plus a glyph of plain shapes. The
same shapes become the SVG masters here, the Android adaptive/monochrome vector drawables, and (through render.js
and the PNG/ICO step in build.sh) the desktop icons. Only the Python standard library is needed.

    python3 icons.py svg <dir>        # SVG masters, one per icon
    python3 icons.py android <res>    # Benchyard's launcher icon into an Android res folder
    python3 icons.py go <file.go>     # pve-runners' setup page favicon as a Go constant
"""
import os
import sys

# Colours from the app theme (android/.../ui/theme/Theme.kt), plus one blueprint blue for the runners.
INK = "#1F2125"
GRID_D = "#2A2C31"
TICK_D = "#3A3C42"
PAPER = "#F5F4F0"
GRID_L = "#E4E2DA"
TICK_L = "#CFCBC0"
AMBER = "#F0C66E"
AMBER_D = "#C4953A"
AMBER_GRID = "#E3B659"
AMBER_TICK = "#C99A45"
LIGHT = "#E2E0DA"
MUTED = "#9D9A92"
GREEN = "#5CBF8E"
GREEN_D = "#3F9B72"
BLUE = "#7FA7CF"
CHAR = "#2A2925"


# A shape: (kind, path data, colour, stroke width or 0 for a fill). Paths use only M/L/H/V/A/Z in absolute
# coordinates on a 512 grid, which both SVG and Android's VectorDrawable read the same way.
def rect(x, y, w, h, color, stroke=0):
    if stroke:
        return ("stroke", f"M{x} {y} H{x + w} V{y + h} H{x} Z", color, stroke)
    return ("fill", f"M{x} {y} H{x + w} V{y + h} H{x} Z", color, 0)


def fill(d, color):
    return ("fill", d, color, 0)


def line(d, color, width):
    return ("stroke", d, color, width)


def bench(top, legs, box, led, spark):
    return [
        rect(170, 146, 132, 84, box, 16),  # a server unit on the bench
        rect(192, 172, 52, 12, box),
        rect(192, 196, 36, 12, box),
        rect(262, 172, 20, 20, led),
        rect(120, 238, 272, 42, top),  # the bench top
        fill("M150 280 H186 L178 384 H146 Z", legs),
        fill("M326 280 H362 L366 384 H334 Z", legs),
        rect(170, 330, 172, 14, legs),
        fill("M352 122 L360 156 L394 164 L360 172 L352 206 L344 172 L310 164 L344 156 Z", spark),  # the spark
    ]


def agent(frame, prompt):
    return [
        rect(120, 190, 232, 184, frame, 16),  # a terminal window
        rect(120, 190, 232, 40, frame),
        line("M158 266 L202 298 L158 330", prompt, 18),
        rect(220, 320, 72, 18, prompt),
        rect(336, 154, 20, 20, prompt),  # signal arcs: it answers over the network
        line("M346 124 A40 40 0 0 1 386 164", prompt, 16),
        line("M346 88 A76 76 0 0 1 422 164", prompt, 16),
    ]


def runners(slab, lines, accent):
    return [
        rect(176, 150, 190, 52, slab, 16),  # three runner containers, offset as if moving right
        rect(156, 230, 190, 52, accent),
        rect(136, 310, 190, 52, slab, 16),
        rect(96, 168, 52, 16, lines),
        rect(96, 248, 32, 16, lines),
        rect(80, 328, 28, 16, lines),
        line("M376 226 L412 256 L376 286", accent, 18),
    ]


def pc_runners(frame, accent):
    return [
        rect(104, 128, 304, 212, frame, 16),  # a PC monitor with the runners inside
        rect(236, 340, 40, 36, frame),
        rect(168, 376, 176, 18, frame),
        rect(160, 170, 142, 40, frame, 14),
        rect(140, 236, 142, 40, accent),
        line("M312 226 L348 256 L312 286", accent, 18),
    ]


# name: (tile colour, grid, ticks, glyph)
ICONS = {
    "benchyard-android": (INK, GRID_D, TICK_D, bench(AMBER, LIGHT, LIGHT, GREEN, AMBER)),
    "benchyard-windows": (PAPER, GRID_L, TICK_L, bench(AMBER_D, CHAR, CHAR, GREEN_D, AMBER_D)),
    "benchyard-linux": (AMBER, AMBER_GRID, AMBER_TICK, bench(CHAR, CHAR, CHAR, PAPER, PAPER)),
    "benchyard-agent": (INK, GRID_D, TICK_D, agent(LIGHT, GREEN)),
    "pve-runners": (INK, GRID_D, TICK_D, runners(LIGHT, MUTED, BLUE)),
    "runner-manager": (INK, GRID_D, TICK_D, pc_runners(LIGHT, BLUE)),
}


def grid_paths(lo, hi, step=32):
    return [f"M{p} {lo} V{hi}" for p in range(lo + step, hi, step)] + [f"M{lo} {p} H{hi}" for p in range(lo + step, hi, step)]


TICKS = ["M56 82 V56 H82", "M456 82 V56 H430", "M56 430 V456 H82", "M456 430 V456 H430"]


def svg(name):
    bg, grid, tick, glyph = ICONS[name]
    out = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512">',
           '<defs><clipPath id="t"><rect x="16" y="16" width="480" height="480" rx="72"/></clipPath></defs>',
           f'<g clip-path="url(#t)"><rect width="512" height="512" fill="{bg}"/>',
           f'<path d="{" ".join(grid_paths(16, 496))}" stroke="{grid}" stroke-width="2"/></g>',
           f'<path d="{" ".join(TICKS)}" fill="none" stroke="{tick}" stroke-width="6" stroke-linecap="square"/>']
    for kind, d, color, width in glyph:
        if kind == "fill":
            out.append(f'<path d="{d}" fill="{color}"/>')
        else:
            out.append(f'<path d="{d}" fill="none" stroke="{color}" stroke-width="{width}" stroke-linecap="square"/>')
    out.append("</svg>")
    return "\n".join(out) + "\n"


def vector(paths, comment):
    """An Android VectorDrawable, 108 dp on the 512 grid (adaptive icon layers are 108 dp, 72 dp of them visible)."""
    out = ['<?xml version="1.0" encoding="utf-8"?>', f"<!-- {comment} Generated by design/icons/icons.py. -->",
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
           '    android:width="108dp" android:height="108dp"',
           '    android:viewportWidth="512" android:viewportHeight="512">']
    out += paths
    out.append("</vector>")
    return "\n".join(out) + "\n"


def vpath(kind, d, color, width):
    if kind == "fill":
        return f'    <path android:fillColor="{color}" android:pathData="{d}"/>'
    return (f'    <path android:strokeColor="{color}" android:strokeWidth="{width}" android:strokeLineCap="square"'
            f' android:pathData="{d}"/>')


def android(res):
    bg, grid, _, glyph = ICONS["benchyard-android"]
    # The launcher's mask shows only the middle 341 of the 512 units, so the corner ticks would be cut off: the
    # adaptive background is the tile colour and grid alone.
    background = [vpath("fill", "M0 0 H512 V512 H0 Z", bg, 0),
                  vpath("stroke", " ".join(grid_paths(0, 512)), grid, 2).replace(' android:strokeLineCap="square"', "")]
    foreground = [vpath(*s) for s in glyph]
    # Themed icons (Android 13+): the system tints this one shape, so every part is the same colour.
    monochrome = [vpath(k, d, "#FFFFFFFF", w) for k, d, _, w in glyph]
    files = {
        "drawable/ic_launcher_background.xml": vector(background, "Benchyard launcher icon: the tile."),
        "drawable/ic_launcher_foreground.xml": vector(foreground, "Benchyard launcher icon: the workbench."),
        "drawable/ic_launcher_monochrome.xml": vector(monochrome, "Benchyard themed icon."),
    }
    adaptive = ('<?xml version="1.0" encoding="utf-8"?>\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@drawable/ic_launcher_background"/>\n'
                '    <foreground android:drawable="@drawable/ic_launcher_foreground"/>\n'
                '    <monochrome android:drawable="@drawable/ic_launcher_monochrome"/>\n'
                '</adaptive-icon>\n')
    files["mipmap-anydpi-v26/ic_launcher.xml"] = adaptive
    files["mipmap-anydpi-v26/ic_launcher_round.xml"] = adaptive
    for rel, text in files.items():
        path = os.path.join(res, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:
            f.write(text)


def go_favicon(path):
    # A data: URI, since the setup page serves everything inline (the host may have no internet).
    text = svg("pve-runners").replace("\n", "").replace('"', "'")
    uri = "data:image/svg+xml," + text.replace("%", "%25").replace("#", "%23").replace("<", "%3C").replace(">", "%3E")
    with open(path, "w") as f:
        f.write("// Code generated by design/icons/icons.py; DO NOT EDIT.\n\npackage setup\n\n"
                "// favicon is the pve-runners icon for the setup page's browser tab.\n"
                f'const favicon = "{uri}"\n')


if __name__ == "__main__":
    mode, target = sys.argv[1], sys.argv[2]
    if mode == "svg":
        os.makedirs(target, exist_ok=True)
        for name in ICONS:
            with open(os.path.join(target, name + ".svg"), "w") as f:
                f.write(svg(name))
    elif mode == "android":
        android(target)
    elif mode == "go":
        go_favicon(target)
    else:
        sys.exit(f"unknown mode {mode}")
