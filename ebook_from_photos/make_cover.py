#!/usr/bin/env python3
"""Cut the book cover out of the full-screen screenshot of the reader's page 0.

The screenshot is the whole phone screen: status bar, reader chrome, the white
page with the cover inside, and the page counter. The cover is the only large
dark-teal area, so its bounding box is found by colour, widened a little to
keep the cover's own white frame, and cropped.
"""

from __future__ import annotations

import argparse
from pathlib import Path

from PIL import Image

TEAL = (14, 89, 94)
TOL = 40


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("shot", type=Path)
    ap.add_argument("-o", "--output", type=Path, required=True)
    ap.add_argument("--margin", type=int, default=26)
    args = ap.parse_args()

    im = Image.open(args.shot).convert("RGB")
    w, h = im.size
    px = im.load()
    xs, ys = [], []
    for y in range(0, h, 2):
        for x in range(0, w, 2):
            r, g, b = px[x, y]
            if abs(r - TEAL[0]) <= TOL and abs(g - TEAL[1]) <= TOL and abs(b - TEAL[2]) <= TOL:
                xs.append(x)
                ys.append(y)
    if not xs:
        raise SystemExit("no cover-coloured pixels found")
    left, right = min(xs) - args.margin, max(xs) + args.margin
    top, bottom = min(ys) - args.margin, max(ys) + args.margin
    left, top = max(left, 0), max(top, 0)
    right, bottom = min(right, w), min(bottom, h)
    cover = im.crop((left, top, right, bottom))
    cover.save(args.output)
    print(f"{args.output}  {cover.size[0]}x{cover.size[1]}  from {args.shot}")


if __name__ == "__main__":
    main()
