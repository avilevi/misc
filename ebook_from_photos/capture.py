#!/usr/bin/env python3
"""Capture every page of a book open in the עברית reader (com.yit.evritViewer).

The reader draws the current chapter in a WebView whose accessibility tree
exposes one node per paragraph. A paragraph with inline styling (a book title
in italics, a footnote marker) arrives as a View wrapping several TextViews, so
a block's text is the concatenation of its subtree. The reader also re-exposes
the whole chapter so far on every page of that chapter, which means the last
page of a chapter holds its complete text.

Pages are turned with adb swipes and every page is dumped to JSON, so the run
is resumable and the EPUB assembler works from files, not the phone.

    python3 capture.py --serial 192.168.31.138:46647 --start 0 --end 187
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ADB = os.path.expanduser("~/android-sdk/platform-tools/adb")
PKG = "com.yit.evritViewer"
COUNTER_ID = "amountOfPagesFromTotalPagesTextView"
LEFT_ID = "pagesLeftOnChapterTextView"

SWIPE_FWD = ("200", "1200", "900", "1200")
SWIPE_BACK = ("900", "1200", "200", "1200")
SWIPE_MS = "300"


def adb(serial: str, *args: str, timeout: int = 60) -> str:
    r = subprocess.run(
        [ADB, "-s", serial, *args], capture_output=True, text=True, timeout=timeout
    )
    if r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {r.stderr.strip()}")
    return r.stdout


def top_activity(serial: str) -> tuple[str | None, str | None]:
    out = adb(serial, "shell", "dumpsys", "activity", "activities")
    m = re.search(r"topResumedActivity=.*?\s([\w.]+)/([\w.$]+)", out)
    return (m.group(1), m.group(2)) if m else (None, None)


def dump_xml(serial: str, path: Path) -> str | None:
    for _ in range(4):
        try:
            adb(serial, "shell", "rm", "-f", "/sdcard/ui.xml")
            out = adb(serial, "shell", "uiautomator", "dump", "/sdcard/ui.xml")
            if "dumped" not in out.lower():
                time.sleep(1.0)
                continue
            xml = adb(serial, "shell", "cat", "/sdcard/ui.xml")
        except (RuntimeError, subprocess.TimeoutExpired):
            # uiautomator intermittently exits non-zero ("could not get idle
            # state"); it is not a reason to abandon the run
            time.sleep(1.0)
            continue
        if not xml.lstrip().startswith("<?"):
            time.sleep(1.0)
            continue
        path.write_text(xml, encoding="utf-8")
        return xml
    return None


def node_text(n: ET.Element) -> str:
    parts = [n.get("text") or ""]
    for c in n:
        parts.append(node_text(c))
    return "".join(parts)


def parse_page(xml: str) -> dict:
    root = ET.fromstring(xml)
    counter = left = None
    webview = None
    for n in root.iter("node"):
        rid = n.get("resource-id") or ""
        if rid.endswith(COUNTER_ID):
            m = re.search(r"(\d+)", n.get("text") or "")
            counter = int(m.group(1)) if m else None
        elif rid.endswith(LEFT_ID):
            m = re.search(r"(\d+)", n.get("text") or "")
            left = int(m.group(1)) if m else None
        if n.get("class") == "android.webkit.WebView" and webview is None:
            webview = n

    container = None
    if webview is not None:
        for n in webview.iter("node"):
            rid = n.get("resource-id") or ""
            if (
                n.get("class") == "android.view.View"
                and rid
                and not rid.startswith("com.")
                and re.search(r"-\d+$", rid)
                and len(n)
            ):
                container = n
                break
        if container is None:
            container = webview

    blocks = []
    if container is not None:
        for ch in container:
            if ch.tag != "node":
                continue
            blocks.append(
                {
                    "text": node_text(ch),
                    "rid": ch.get("resource-id") or "",
                    "cls": ch.get("class") or "",
                }
            )
    return {"counter": counter, "pages_left": left, "blocks": blocks}


def swipe(serial: str, direction: int) -> None:
    coords = SWIPE_FWD if direction > 0 else SWIPE_BACK
    adb(serial, "shell", "input", "swipe", *coords, SWIPE_MS)


def read_page(serial: str, tmp: Path) -> dict:
    xml = dump_xml(serial, tmp)
    if xml is None:
        raise RuntimeError("uiautomator dump failed three times")
    return parse_page(xml)


def ensure(serial: str, target: int, settle: float, tmp: Path,
           max_steps: int = 60) -> dict:
    """Swipe one page at a time until the reader sits on `target`.

    One page per swipe with a check after each: a back-swipe at the cover
    closes the book back to the library, so overshooting is not recoverable
    and batching swipes is how it happened the first time.
    """
    data = read_page(serial, tmp)
    steps = 0
    while data["counter"] != target:
        c = data["counter"]
        if c is None:
            raise RuntimeError(
                f"no page counter in the dump while heading to {target} — "
                "the reader probably left the book"
            )
        if steps >= max_steps:
            raise RuntimeError(
                f"could not reach page {target} after {steps} swipes "
                f"(reader says {c})"
            )
        pkg, act = top_activity(serial)
        if pkg != PKG:
            raise RuntimeError(f"{pkg}/{act} came to the front at page {c}")
        if c == 0 and target < c:
            raise RuntimeError("asked to go before the cover")
        swipe(serial, 1 if target > c else -1)
        steps += 1
        time.sleep(settle)
        data = read_page(serial, tmp)
    return data


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--serial", required=True)
    ap.add_argument("--start", type=int, default=0)
    ap.add_argument("--end", type=int, required=True)
    ap.add_argument("--out", type=Path, default=Path(__file__).parent / "capture")
    ap.add_argument("--settle", type=float, default=1.4)
    args = ap.parse_args()

    out: Path = args.out
    (out / "pages").mkdir(parents=True, exist_ok=True)
    (out / "shots").mkdir(parents=True, exist_ok=True)
    tmp = Path("/tmp/_evrit_page.json")

    pkg, act = top_activity(args.serial)
    if pkg != PKG:
        sys.exit(f"the reader is not in front (top activity: {pkg}/{act}) — open the book first")

    page = args.start
    while page <= args.end:
        pkg, act = top_activity(args.serial)
        if pkg != PKG:
            sys.exit(f"stopped at page {page}: {pkg}/{act} came to the front")

        data = ensure(args.serial, page, args.settle, tmp)
        if not data["blocks"] and page > 0:
            # a dump taken mid-animation comes back empty; a genuinely blank
            # page stays empty on a second look
            time.sleep(1.0)
            data = read_page(args.serial, tmp)
            if data["counter"] != page:
                continue
        data["page"] = page
        (out / "pages" / f"p{page:03d}.json").write_text(
            json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8"
        )

        if page == 0 or not data["blocks"]:
            adb(args.serial, "shell", "screencap", "-p", "/sdcard/shot.png")
            adb(args.serial, "pull", "/sdcard/shot.png",
                str(out / "shots" / f"p{page:03d}.png"))

        print(
            f"page {page:3d}: {len(data['blocks']):3d} blocks, "
            f"{data['pages_left']} left in chapter",
            flush=True,
        )
        page += 1
        if page <= args.end:
            swipe(args.serial, 1)
            time.sleep(args.settle)


if __name__ == "__main__":
    main()
