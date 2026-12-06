#!/usr/bin/env python3
"""Detect the printed section letters in the page photographs.

In this book a section starts with a single Hebrew letter (or two, e.g. יא)
set centred on a line of its own, with a blank line above and below. Google
Drive OCR finds most of them but not all: it reads ב as ג, and it drops some
letters outright (see the README). The letters are therefore recovered from
the images, where the layout is unambiguous: a marker is a short horizontal
cluster centred on the text column.

The markers are numbered sequentially inside each chapter (א, ב, ג, ...).
A chapter can start in the middle of a page; markers above the centred chapter
heading on that page belong to the previous chapter, so the heading position
is detected too.

Output is TSV used by assemble_book.py --sections:

    page  letter  chapter  y0  y1  width  body_top  body_bottom  target_y

body_top/body_bottom are the vertical extent of the body text on the page and
target_y is the top of the first text line below the marker; together they let
assemble_book.py interpolate where in the OCR text the marker belongs.

Requires Pillow and numpy (pip install pillow numpy).

Usage:
    python3 detect_sections.py structure.json images.list \
        --archive pages.zip -o sections.tsv
"""

from __future__ import annotations

import argparse
import io
import json
import sys
import zipfile
from pathlib import Path

try:
    from PIL import Image
    import numpy as np
except ImportError:  # pragma: no cover - documented dependency
    sys.exit("detect_sections.py needs Pillow and numpy: pip install pillow numpy")

# A marker is narrower than 6% of the page and centred on the text column.
MARKER_MAX_WIDTH = 0.06
MARKER_CENTER_TOLERANCE = 0.03
# Chapter headings are centred and wider than a marker, but narrower than a
# justified body line (which fills the measure).
HEADING_MIN_WIDTH = 0.06
HEADING_MAX_WIDTH = 0.65
# Bands closer together than this belong to the same heading block (a title
# spread over two lines).
HEADING_JOIN = 0.04  # fraction of page height


def load_pages(images_list: Path) -> dict[int, str]:
    """index -> image basename, one line per image: index, timestamp, path."""
    pages: dict[int, str] = {}
    for line in images_list.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        pages[int(parts[0])] = parts[2].rsplit("/", 1)[-1]
    return pages


def band_rows(dark: np.ndarray) -> list[tuple[int, int]]:
    """Group rows containing ink into text bands, merging small gaps."""
    rows = dark.sum(axis=1)
    ys = np.where(rows > 0)[0]
    if len(ys) == 0:
        return []
    bands: list[tuple[int, int]] = []
    start = prev = int(ys[0])
    for y in ys[1:]:
        y = int(y)
        if y - prev <= 4:
            prev = y
        else:
            bands.append((start, prev))
            start = prev = y
    bands.append((start, prev))
    return bands


def band_clusters(dark: np.ndarray, y0: int, y1: int, gap: int) -> list[tuple[int, int]]:
    """Horizontal clusters inside one text band.

    A stray speck on the page can share a row with a section letter; splitting
    the band at wide horizontal gaps keeps the letter as its own cluster.
    """
    cols = np.where(dark[y0 : y1 + 1].any(axis=0))[0]
    if len(cols) == 0:
        return []
    runs: list[tuple[int, int]] = []
    start = prev = int(cols[0])
    for x in cols[1:]:
        x = int(x)
        if x - prev <= gap:
            prev = x
        else:
            runs.append((start, prev))
            start = prev = x
    runs.append((start, prev))
    return runs


def page_layout(image: Image.Image):
    a = np.array(image.convert("L"))
    dark = a < 128
    H, W = a.shape
    bands = band_rows(dark)
    clusters = []
    for y0, y1 in bands:
        for x0, x1 in band_clusters(dark, y0, y1, int(0.05 * W)):
            clusters.append((y0, y1, x0, x1, x1 - x0 + 1))
    wide = [(x0 + x1) / 2 for _y0, _y1, x0, x1, w in clusters if w > 0.5 * W]
    center = float(np.median(wide)) if wide else W / 2
    return clusters, center, W, H


def find_markers(clusters, center: float, W: int):
    return [
        (y0, y1, x0, x1)
        for y0, y1, x0, x1, w in clusters
        if w < MARKER_MAX_WIDTH * W and abs((x0 + x1) / 2 - center) < MARKER_CENTER_TOLERANCE * W
    ]


def find_heading(clusters, center: float, W: int, H: int) -> int | None:
    """Return the top of the last centred, non-body line on the page.

    Part title lines and the chapter heading are both centred; the heading is
    the last block before the chapter's text begins. A title spread over two
    lines is one block; the split is taken after its last line.
    """
    candidates = [
        (y0, y1)
        for y0, y1, x0, x1, w in clusters
        if HEADING_MIN_WIDTH * W < w < HEADING_MAX_WIDTH * W
        and abs((x0 + x1) / 2 - center) < MARKER_CENTER_TOLERANCE * W
    ]
    if not candidates:
        return None
    groups: list[list[tuple[int, int]]] = []
    current = [candidates[0]]
    for c in candidates[1:]:
        if c[0] - current[-1][1] < HEADING_JOIN * H:
            current.append(c)
        else:
            groups.append(current)
            current = [c]
    groups.append(current)
    return groups[-1][-1][0]


def body_extent(clusters, W: int) -> tuple[int, int] | None:
    """Vertical extent of justified body lines (headers are not full width)."""
    wide = [(y0, y1) for y0, y1, x0, x1, w in clusters if w > 0.5 * W]
    if not wide:
        return None
    return min(y0 for y0, _ in wide), max(y1 for _, y1 in wide)


def next_line_top(clusters, marker_y1: int, body_bottom: int) -> int:
    below = [y0 for y0, _y1, _x0, _x1, _w in clusters if y0 > marker_y1]
    return min(below) if below else body_bottom


def heb_numeral(n: int) -> str:
    """Standard Hebrew numeral without punctuation, 1..400 (טו/טז for 15/16)."""
    if n <= 0 or n > 400:
        raise ValueError(f"unsupported section number: {n}")
    ones = ["", "א", "ב", "ג", "ד", "ה", "ו", "ז", "ח", "ט"]
    tens = ["", "י", "כ", "ל", "מ", "נ", "ס", "ע", "פ", "צ"]
    if n == 15:
        return "טו"
    if n == 16:
        return "טז"
    if n < 10:
        return ones[n]
    if n < 100:
        t, r = divmod(n, 10)
        return tens[t] + ones[r]
    hundreds = ["", "ק", "ר", "ש", "ת"]
    h, r = divmod(n, 100)
    return hundreds[h] + (heb_numeral(r) if r else "")


def chapter_starts(structure: dict) -> list[tuple[int, str, str]]:
    chapters = []
    for part in structure["parts"]:
        for ch in part["chapters"]:
            chapters.append((ch["start_page"], part["title"], ch["title"]))
    chapters.sort()
    return chapters


def chapter_for(page: int, starts: list[int]) -> int:
    idx = 0
    for i, start in enumerate(starts):
        if start <= page:
            idx = i
        else:
            break
    return idx


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("structure", type=Path)
    ap.add_argument("images_list", type=Path)
    ap.add_argument("--archive", type=Path, help="zip holding the page images")
    ap.add_argument("--images-dir", type=Path, help="or a directory of page images")
    ap.add_argument("--first-page", type=int, default=5)
    ap.add_argument("--last-page", type=int, default=465)
    ap.add_argument("-o", "--output", type=Path, required=True)
    args = ap.parse_args()

    if not args.archive and not args.images_dir:
        sys.exit("give --archive or --images-dir")

    structure = json.loads(args.structure.read_text(encoding="utf-8"))
    chapters = chapter_starts(structure)
    starts = [c[0] for c in chapters]
    pages = load_pages(args.images_list)

    archive = None
    names: dict[str, str] = {}
    if args.archive:
        archive = zipfile.ZipFile(args.archive)
        names = {
            m.rsplit("/", 1)[-1]: m
            for m in archive.namelist()
            if not m.endswith("/")
        }

    def open_page(page: int):
        name = pages[page]
        if archive:
            return Image.open(io.BytesIO(archive.read(names[name])))
        return Image.open(args.images_dir / name)

    # page -> list of marker dicts
    by_page: dict[int, list[dict]] = {}
    missing: list[int] = []
    for page in range(args.first_page, args.last_page + 1):
        name = pages.get(page)
        if name is None or (archive and name not in names):
            missing.append(page)
            continue
        with open_page(page) as im:
            clusters, center, W, H = page_layout(im)
        extent = body_extent(clusters, W)
        if extent is None:
            missing.append(page)
            continue
        markers = []
        for y0, y1, _x0, _x1 in find_markers(clusters, center, W):
            markers.append(
                {
                    "y0": y0,
                    "y1": y1,
                    "top": extent[0],
                    "bottom": extent[1],
                    "target": next_line_top(clusters, y1, extent[1]),
                }
            )
        if markers:
            by_page[page] = markers

    # Assign markers to chapters, splitting a chapter's opening page at the
    # centred heading: markers above it finish the previous chapter.
    assigned: dict[int, list[dict]] = {i: [] for i in range(len(chapters))}
    heading_missing: list[int] = []
    for page, markers in sorted(by_page.items()):
        k = chapter_for(page, starts)
        heading = None
        if page == starts[k] and starts.count(page) == 1:
            with open_page(page) as im:
                clusters, center, W, H = page_layout(im)
            heading = find_heading(clusters, center, W, H)
            if heading is None:
                heading_missing.append(page)
        for m in markers:
            chapter = k
            if heading is not None and m["y0"] < heading and k > 0:
                chapter = k - 1
            assigned.setdefault(chapter, []).append({**m, "page": page})

    rows = []
    summary = []
    for idx, (start, _part, title) in enumerate(chapters):
        marks = sorted(assigned.get(idx, []), key=lambda m: (m["page"], m["y0"]))
        for n, m in enumerate(marks, 1):
            rows.append(
                (
                    m["page"],
                    heb_numeral(n),
                    idx + 1,
                    m["y0"],
                    m["y1"],
                    m["y1"] - m["y0"] + 1,
                    m["top"],
                    m["bottom"],
                    m["target"],
                )
            )
        summary.append((idx + 1, start, title, len(marks), heb_numeral(len(marks)) if marks else ""))

    with args.output.open("w", encoding="utf-8") as f:
        f.write("# page\tletter\tchapter\ty0\ty1\theight\tbody_top\tbody_bottom\ttarget_y\n")
        for row in rows:
            f.write("\t".join(str(v) for v in row) + "\n")

    print(f"pages: {args.last_page - args.first_page + 1}  markers: {len(rows)}")
    for idx, start, title, count, last in summary:
        print(f"  {idx:2d}  p{start:<4d} {count:2d} section(s)  last={last or '-'}  {title}")
    if missing:
        print(f"  !! {len(missing)} page(s) had no image or no body text: {missing}", file=sys.stderr)
    if heading_missing:
        print(f"  !! no chapter heading found on start page(s): {heading_missing}", file=sys.stderr)
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
