#!/usr/bin/env python3
"""Capture chapter-start pages by jumping through the reader's own TOC.

Capture.py's linear walk re-dumps the whole chapter on every page, which is
slow; the reader exposes the whole chapter in its accessibility tree on any of
its pages, so one page per chapter is enough. The TOC jumps straight to a
chapter (its page numbers are the reader's page numbers), so this fills in
only the chapters the linear walk did not reach.

    python3 jump_capture.py --serial 192.168.31.138:46647 --pages 59 75 93 ...
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import capture as C

CENTER = (540, 1200)
SCROLL_DOWN = ("540", "1900", "540", "800")
SCROLL_UP = ("540", "800", "540", "1900")


def nodes_with_text(xml: str):
    root = ET.fromstring(xml)
    out = []
    for n in root.iter("node"):
        t = n.get("text") or ""
        if not t:
            continue
        b = n.get("bounds") or ""
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", b)
        out.append((t, tuple(map(int, m.groups())) if m else None))
    return out


def toc_rows(xml: str):
    items = nodes_with_text(xml)
    rows = []
    i = 0
    while i < len(items) - 1:
        t, b = items[i]
        nxt, _nb = items[i + 1]
        if nxt.startswith("עמ"):
            m = re.search(r"(\d+)", nxt)
            if m:
                rows.append((t, int(m.group(1)), b))
            i += 2
        else:
            i += 1
    return rows


def tap_bounds(serial: str, b) -> None:
    x = (b[0] + b[2]) // 2
    y = (b[1] + b[3]) // 2
    C.adb(serial, "shell", "input", "tap", str(x), str(y))


def open_toc(serial: str, tmp: Path) -> bool:
    xml = C.dump_xml(serial, tmp)
    if xml and "chaptersImageView" not in xml:
        C.adb(serial, "shell", "input", "tap", str(CENTER[0]), str(CENTER[1]))
        time.sleep(0.9)
        xml = C.dump_xml(serial, tmp)
    if not xml or "chaptersImageView" not in xml:
        return False
    root = ET.fromstring(xml)
    for n in root.iter("node"):
        if (n.get("resource-id") or "").endswith("chaptersImageView"):
            b = n.get("bounds") or ""
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", b)
            if m:
                tap_bounds(serial, tuple(map(int, m.groups())))
                time.sleep(1.3)
                return True
    return False


def find_row(serial: str, tmp: Path, target: int):
    for _ in range(14):
        xml = C.dump_xml(serial, tmp)
        if xml is None:
            time.sleep(0.8)
            continue
        rows = toc_rows(xml)
        if not rows:
            time.sleep(0.8)
            continue
        for title, page, b in rows:
            if page == target and b:
                return title, page, b
        pages = [p for _t, p, _b in rows]
        down = max(pages) < target
        C.adb(serial, "shell", "input", "swipe",
              *(SCROLL_DOWN if down else SCROLL_UP), "400")
        time.sleep(0.9)
    return None


def capture_page(serial: str, out: Path, tmp: Path, page: int, settle: float) -> dict | None:
    data = C.ensure(serial, page, settle, tmp, max_steps=12)
    if not data["blocks"]:
        time.sleep(1.0)
        data = C.read_page(serial, tmp)
        if data["counter"] != page:
            return None
    data["page"] = page
    (out / "pages" / f"p{page:03d}.json").write_text(
        json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8"
    )
    if page == 0 or not data["blocks"]:
        C.adb(serial, "shell", "screencap", "-p", "/sdcard/shot.png")
        C.adb(serial, "pull", "/sdcard/shot.png", str(out / "shots" / f"p{page:03d}.png"))
    print(f"page {page:3d}: {len(data['blocks']):3d} blocks", flush=True)
    return data


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--serial", required=True)
    ap.add_argument("--pages", type=int, nargs="+", required=True)
    ap.add_argument("--out", type=Path, default=Path(__file__).parent / "capture")
    ap.add_argument("--settle", type=float, default=1.4)
    ap.add_argument("--plus-one", action="store_true",
                    help="also capture the page after each target")
    args = ap.parse_args()

    out: Path = args.out
    (out / "pages").mkdir(parents=True, exist_ok=True)
    (out / "shots").mkdir(parents=True, exist_ok=True)
    tmp = Path("/tmp/_evrit_page.json")

    pkg, act = C.top_activity(args.serial)
    if pkg != C.PKG:
        sys.exit(f"the reader is not in front (top activity: {pkg}/{act})")

    failed = []
    for target in args.pages:
        if not open_toc(args.serial, tmp):
            failed.append((target, "TOC would not open"))
            continue
        row = find_row(args.serial, tmp, target)
        if row is None:
            failed.append((target, "entry not found in the TOC"))
            # close the TOC by pressing back
            C.adb(args.serial, "shell", "input", "keyevent", "KEYCODE_BACK")
            time.sleep(0.8)
            continue
        title, page, b = row
        tap_bounds(args.serial, b)
        time.sleep(1.6)
        data = capture_page(args.serial, out, tmp, target, args.settle)
        if data is None:
            failed.append((target, "landed on the wrong page"))
        if args.plus_one and target < 187:
            C.swipe(args.serial, 1)
            time.sleep(args.settle)
            capture_page(args.serial, out, tmp, target + 1, args.settle)

    if failed:
        for t, why in failed:
            print(f"FAILED {t}: {why}")
        sys.exit(1)


if __name__ == "__main__":
    main()
