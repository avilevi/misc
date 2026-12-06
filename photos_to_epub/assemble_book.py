#!/usr/bin/env python3
"""Assemble cached OCR pages into chapter text files plus an EPUB manifest.

The page images are one printed page each, in order. The printed page number
equals the image index (body starts at page 5). Chapter boundaries and titles
come from the printed table of contents in structure.json, which is more
reliable than OCR of the running headers.

Running headers are removed in two passes: first collect the first content line
of every page, then treat lines that repeat across pages (or match a known
part/chapter title) as headers.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from collections import Counter
from difflib import SequenceMatcher
from pathlib import Path

HEB_NUM = re.compile(r"^[א-ת]{1,3}[.'\"׳״]?$")
HEB_VALUES = {
    "א": 1, "ב": 2, "ג": 3, "ד": 4, "ה": 5, "ו": 6, "ז": 7, "ח": 8, "ט": 9,
    "י": 10, "כ": 20, "ל": 30, "מ": 40, "נ": 50, "ס": 60, "ע": 70, "פ": 80,
    "צ": 90, "ק": 100, "ר": 200, "ש": 300, "ת": 400,
}
UNDERSCORE = re.compile(r"^_+$")
DIGITS = re.compile(r"^[\d\s.,:;'\"\-–—]+$")
TERMINAL = tuple('."\'”’?!:;…׃')
HEADER_PREFIX = ("פרק ", "ספר ")
# A section marker injected from detect_sections.py. The private-use prefix
# cannot occur in OCR text and keeps the marker distinct from OCR's own
# (occasionally wrong) one-letter lines.
SENTINEL = "M:"


def heb_num(s: str) -> int | None:
    s = s.strip(" .'\"׳״")
    if not s or any(c not in HEB_VALUES for c in s):
        return None
    return sum(HEB_VALUES[c] for c in s)


def join_text(a: str, b: str) -> str:
    """Join two line fragments, dropping the duplicated edge OCR often leaves
    when it moves a running header between the two halves of a line."""
    b = b.lstrip()
    if a and len(b) >= 2 and b[1] == "," and a.rstrip().endswith(b[0] + ","):
        b = b[2:].lstrip()
    return a + " " + b


def norm(s: str) -> str:
    s = re.sub(r"[^א-ת0-9 ]", "", s)
    return " ".join(s.split())


def similar(a: str, b: str) -> float:
    return SequenceMatcher(None, norm(a), norm(b)).ratio()


def strip_leading(text: str) -> list[str]:
    """Drop BOM, underscore rules and blank lines from the start."""
    lines = [l.strip().lstrip("﻿") for l in text.splitlines()]
    while lines and (not lines[0] or UNDERSCORE.match(lines[0])):
        lines.pop(0)
    return lines


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("structure", type=Path)
    ap.add_argument("ocrdir", type=Path)
    ap.add_argument("outdir", type=Path)
    ap.add_argument("--end-page", type=int, default=465)
    ap.add_argument(
        "--sections",
        type=Path,
        help="sections.tsv from detect_sections.py (restores the printed section letters)",
    )
    ap.add_argument(
        "--overrides",
        type=Path,
        help="optional page/letter/anchor rows for markers the layout guess places wrongly",
    )
    args = ap.parse_args()

    overrides: dict[tuple[int, str], str] = {}
    if args.overrides:
        for raw in args.overrides.read_text(encoding="utf-8").splitlines():
            if not raw.strip() or raw.startswith("#"):
                continue
            page, letter, anchor = raw.split("\t", 2)
            overrides[(int(page), letter)] = anchor.strip()

    sections: dict[int, list[dict]] = {}
    if args.sections:
        for raw in args.sections.read_text(encoding="utf-8").splitlines():
            if not raw.strip() or raw.startswith("#"):
                continue
            page, letter, chapter, y0, _y1, _height, top, bottom, target = raw.split("\t")
            sections.setdefault(int(page), []).append(
                {
                    "letter": letter,
                    "chapter": int(chapter),
                    "y0": int(y0),
                    "top": int(top),
                    "bottom": int(bottom),
                    "target": int(target),
                }
            )

    st = json.loads(args.structure.read_text(encoding="utf-8"))
    chapters = []
    for pi, part in enumerate(st["parts"]):
        for ci, ch in enumerate(part["chapters"]):
            chapters.append(
                {
                    "part_i": pi,
                    "part_title": part["title"],
                    "title": ch["title"],
                    "start": ch["start_page"],
                    "is_part_first": ci == 0,
                }
            )
    chapters.sort(key=lambda c: c["start"])

    def chapter_for(page: int) -> int:
        idx = 0
        for i, c in enumerate(chapters):
            if c["start"] <= page:
                idx = i
            else:
                break
        return idx

    pages = {}
    for p in range(5, args.end_page + 1):
        f = args.ocrdir / f"{p:04d}.txt"
        if not f.exists():
            print(f"missing OCR for page {p}", file=sys.stderr)
            continue
        pages[p] = strip_leading(f.read_text(encoding="utf-8"))

    known_titles = [t for c in chapters for t in (c["title"], c["part_title"]) if t]
    known_titles += [st["title"]]
    part_titles = {part["start_page"]: norm(part["title"]) for part in st["parts"]}

    def is_header(line: str, page: int) -> bool:
        if not line or len(line) > 90:
            return False
        # A chapter title OCR'd over two lines can leave "פרק" alone on the
        # first line; it is three letters and would otherwise look like a
        # section numeral, so catch it before that guard.
        if line in ("פרק", "ספר"):
            return True
        # A line of one to three Hebrew letters may be a section numeral, not a
        # header; never strip those here (the numeral pass decides later).
        if HEB_NUM.match(line):
            return False
        # OCR sometimes repeats the running head at the bottom of the page, so
        # titles are removed wherever they occur, not only in the top lines.
        if line.startswith(HEADER_PREFIX) and len(line) < 70:
            return True
        if any(similar(line, t) >= 0.84 for t in known_titles):
            return True
        # On a part's opening page the title is split over two lines, e.g.
        # "ספר ראשון" / "ארץ חפץ"; take a fragment only there, never elsewhere
        # (common words like "העיר" also occur inside chapter titles).
        n = norm(line)
        return page in part_titles and len(n) >= 4 and n in part_titles[page]

    out_chapters = {}
    current = None
    pending = []  # paragraphs of the open chapter
    page_report = []
    marker_last: dict[int, int] = {}
    marker_log: list[str] = []

    def marker_value(line: str, ch_idx: int) -> int | None:
        """Pure check: is this line a plausible section numeral?"""
        if not HEB_NUM.match(line):
            return None
        value = heb_num(line)
        if value is None:
            return None
        last = marker_last.get(ch_idx, 0)
        return value if value <= max(6, last + 4) else None

    def accept_marker(line: str, ch_idx: int) -> None:
        value = marker_value(line, ch_idx)
        if value is None:
            return
        marker_last[ch_idx] = max(marker_last.get(ch_idx, 0), value)
        marker_log.append(f"{ch_idx+1}\t{value}\t{line.strip(' .' + chr(34))}")

    def flush_page_paragraphs(paragraphs: list[str], ch_idx: int, page: int) -> None:
        nonlocal current, pending
        if current is None or ch_idx != current:
            if current is not None:
                out_chapters[current] = pending
            current = ch_idx
            pending = []
        for kind, text in paragraphs:
            if kind == "break":
                # a dropped section numeral: it still ends the paragraph
                pending.append(("break", ""))
            elif kind == "marker":
                pending.append(("marker", text))
            elif kind == "verse":
                pending.append(("verse", text))
            else:
                if pending and pending[-1][0] == "p" and not pending[-1][1].rstrip().endswith(TERMINAL):
                    pending[-1] = ("p", join_text(pending[-1][1], text))
                else:
                    pending.append(("p", text))

    def clean_lines(lines: list[str], page: int) -> tuple[list[str], list[str]]:
        cleaned, removed = [], []
        for line in lines:
            if not line or UNDERSCORE.match(line):
                continue
            if DIGITS.match(line) or is_header(line, page):
                removed.append(line)
                continue
            if not norm(line):  # a lone punctuation mark
                continue
            cleaned.append(line)
        return cleaned, removed

    def make_paragraphs(cleaned: list[str], ch_idx: int) -> list[tuple[str, str]]:
        paragraphs: list[tuple[str, str]] = []
        i = 0
        while i < len(cleaned):
            # Three or more consecutive short lines are verse (the book quotes
            # poems and songs); keep each line instead of merging them.
            j = i
            while (
                j < len(cleaned)
                and 3 <= len(cleaned[j]) < 50
                and not cleaned[j].startswith(SENTINEL)
                and marker_value(cleaned[j], ch_idx) is None
            ):
                j += 1
            if j - i >= 3:
                for k in range(i, j):
                    paragraphs.append(("verse", " ".join(cleaned[k].split())))
                i = j
                continue

            line = cleaned[i]
            if line.startswith(SENTINEL):
                paragraphs.append(("marker", line[len(SENTINEL) :].strip()))
            elif marker_value(line, ch_idx) is not None:
                accept_marker(line, ch_idx)
                paragraphs.append(("break", ""))
            else:
                line = " ".join(line.split())
                if paragraphs and paragraphs[-1][0] == "p" and not paragraphs[-1][1].rstrip().endswith(TERMINAL):
                    paragraphs[-1] = ("p", join_text(paragraphs[-1][1], line))
                else:
                    paragraphs.append(("p", line))
            i += 1
        return paragraphs

    def heading_index(lines: list[str], title: str) -> int | None:
        """Find the centered chapter heading on a chapter's opening page.

        A chapter can start in the middle of a page; everything above the
        heading belongs to the previous chapter. The last strong match with
        real body text below it is the centered heading -- an OCR duplicate at
        the foot of a page has nothing but a section numeral below it.
        """
        best = None
        for i, line in enumerate(lines):
            if not line or len(line) > 90 or similar(line, title) < 0.60:
                continue
            if any(len(l.strip()) > 40 for l in lines[i + 1 :]):
                best = i
        return best

    def content_of(src: list[str], page: int) -> list[str]:
        """The lines clean_lines() will keep, minus OCR's own marker lines."""
        cleaned, _removed = clean_lines(src, page)
        return [l.strip() for l in cleaned if not HEB_NUM.match(l)]

    def find_raw_index(src: list[str], text: str) -> int | None:
        wanted = text.strip()
        for j, line in enumerate(src):
            if line.strip() == wanted:
                return j
        return None

    def inject(src: list[str], inserts: list[tuple[str, str]], appends: list[str]) -> list[str]:
        """Insert sentinels before their anchor line; appends go at the end."""
        grouped: dict[int, list[str]] = {}
        for anchor, sentinel in inserts:
            j = find_raw_index(src, anchor)
            if j is None:
                appends.append(sentinel)
            else:
                grouped.setdefault(j, []).append(sentinel)
        out: list[str] = []
        for j, line in enumerate(src):
            out.extend(grouped.get(j, []))
            out.append(line)
        out.extend(appends)
        return out

    def drop_marker_duplicates(lines: list[str], positions: list[int]) -> list[str]:
        """Remove OCR's own copy of a section letter.

        A printed section marker is one or two Hebrew letters and nothing else.
        OCR also turns some paragraph-final words into short lines ("כך.",
        "רץ."); those carry punctuation or three letters and are left alone.
        Only a bare one/two-letter line close to a known marker position is
        dropped.
        """
        positions = sorted(positions)
        used: set[int] = set()
        out: list[str] = []
        seen = 0  # content lines before this one, matching content_of()
        for line in lines:
            stripped = line.strip()
            if re.fullmatch(r"[א-ת]{1,2}", stripped):
                for pos in positions:
                    if pos not in used and abs(seen - pos) <= 1:
                        used.add(pos)
                        break
                else:
                    out.append(line)
            else:
                out.append(line)
            if not HEB_NUM.match(stripped):
                seen += 1
        return out

    def plan_inserts(
        page: int, lines: list[str], split: int | None, ch_idx: int
    ) -> tuple[list, list, list, list, dict[str, list[int]]]:
        """Work out where each printed section marker belongs in this page.

        The marker's height on the page is interpolated against the OCR
        paragraphs by character count. A marker on a chapter's opening page
        is forced to the side of the heading its chapter requires, so a small
        interpolation error cannot move a section across a chapter boundary.
        """
        items = sections.get(page)
        if not items:
            return [], [], [], [], {"before": [], "after": []}

        whole = content_of(lines, page)
        total = sum(len(l) for l in whole) or 1
        cumulative = [0]
        for line in whole:
            cumulative.append(cumulative[-1] + len(line))
        before_src = lines[:split] if split is not None else []
        after_src = lines[split + 1 :] if split is not None else lines
        after_content = content_of(after_src, page)
        before_content = content_of(before_src, page)
        before_ins: list[tuple[str, str]] = []
        after_ins: list[tuple[str, str]] = []
        before_app: list[str] = []
        after_app: list[str] = []
        positions: dict[str, list[int]] = {"before": [], "after": []}

        for m in sorted(items, key=lambda x: x["y0"]):
            after = split is None or m["chapter"] == ch_idx + 1
            src = after_src if after else before_src
            side_content = after_content if after else before_content
            sentinel = SENTINEL + m["letter"]

            override = overrides.get((page, m["letter"]))
            if override is not None and find_raw_index(src, override) is not None:
                (after_ins if after else before_ins).append((override, sentinel))
                positions["after" if after else "before"].append(
                    side_content.index(override) if override in side_content else 0
                )
                continue
            if override is not None:
                print(
                    f"warning: override anchor for page {page} {m['letter']} not found",
                    file=sys.stderr,
                )

            def boundary_y(i: int) -> float:
                return m["top"] + (cumulative[i] / total) * (m["bottom"] - m["top"])

            # A section marker starts a paragraph, so the line before it has
            # to end a sentence. OCR occasionally exports the short last line
            # of a paragraph on its own ("ארוכה."); that is not a paragraph
            # start and must not attract the marker.
            candidates = [
                i
                for i in range(len(whole) + 1)
                if i == 0
                or i == len(whole)
                or whole[i - 1].rstrip().endswith(TERMINAL)
            ]
            best_i = min(candidates, key=lambda i: abs(boundary_y(i) - m["target"]))
            at_end = best_i == len(whole)

            anchor = whole[best_i] if best_i < len(whole) else None
            if anchor is not None and find_raw_index(src, anchor) is None:
                anchor = None  # interpolation landed on the other side of the split
            if anchor is not None:
                (after_ins if after else before_ins).append((anchor, sentinel))
                positions["after" if after else "before"].append(side_content.index(anchor))
            elif after and not at_end:
                if after_content:
                    after_ins.append((after_content[0], sentinel))
                    positions["after"].append(0)
                else:
                    after_app.append(sentinel)
                    positions["after"].append(0)
            elif after:
                after_app.append(sentinel)
                positions["after"].append(len(side_content))
            else:
                before_app.append(sentinel)
                positions["before"].append(len(side_content))
        return before_ins, after_ins, before_app, after_app, positions

    for p in sorted(pages):
        lines = [l for l in pages[p] if l and not UNDERSCORE.match(l)]
        ch_idx = chapter_for(p)
        prev_idx = chapter_for(p - 1) if p > 5 else None
        removed: list[str] = []

        split = None
        if prev_idx is not None and ch_idx != prev_idx and chapters[ch_idx]["title"]:
            split = heading_index(lines, chapters[ch_idx]["title"])
            if split is None:
                print(f"warning: no heading on chapter start page {p} "
                      f"({chapters[ch_idx]['title']})", file=sys.stderr)
        if split is not None:
            before_src = lines[:split]
            after_src = lines[split + 1 :]
        else:
            before_src = []
            after_src = lines

        positions: dict[str, list[int]] = {"before": [], "after": []}
        if sections:
            b_ins, a_ins, b_app, a_app, positions = plan_inserts(p, lines, split, ch_idx)
            before_src = inject(before_src, b_ins, b_app)
            after_src = inject(after_src, a_ins, a_app)

        if split is not None:
            before, removed_before = clean_lines(before_src, p)
            removed += removed_before
            if sections:
                before = drop_marker_duplicates(before, positions["before"])
            if before:
                print(f"split page {p}: {len(before)} line(s) belong to the previous chapter",
                      file=sys.stderr)
            flush_page_paragraphs(make_paragraphs(before, prev_idx), prev_idx, p)

        cleaned, removed_after = clean_lines(after_src, p)
        removed += removed_after
        if sections:
            cleaned = drop_marker_duplicates(cleaned, positions["after"])
        page_report.append((p, removed, cleaned[0][:60] if cleaned else ""))
        flush_page_paragraphs(make_paragraphs(cleaned, ch_idx), ch_idx, p)

    if current is not None:
        out_chapters[current] = pending

    args.outdir.mkdir(parents=True, exist_ok=True)
    textdir = args.outdir / "chapters"
    textdir.mkdir(exist_ok=True)

    manifest_parts = []
    for pi, part in enumerate(st["parts"]):
        entry = {"title": part["title"], "chapters": []}
        for ch in part["chapters"]:
            gi = next(i for i, c in enumerate(chapters) if c["part_i"] == pi and c["title"] == ch["title"] and c["start"] == ch["start_page"])
            blocks = out_chapters.get(gi, [])
            fname = f"chapters/{gi+1:04d}.txt"
            body = [
                f"#M {text}"
                if kind == "marker"
                else f"#V {text}"
                if kind == "verse"
                else text
                for kind, text in blocks
                if kind in ("p", "verse", "marker") and text
            ]
            (args.outdir / fname).write_text("\n\n".join(body) + "\n", encoding="utf-8")
            entry["chapters"].append({"title": ch["title"], "file": str(args.outdir / fname)})
        manifest_parts.append(entry)

    manifest = {
        "title": st["title"],
        "author": st["author"],
        "cover": st.get("cover"),
        "parts": manifest_parts,
    }
    (args.outdir / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8"
    )

    # report
    print(f"pages: {len(pages)}  chapters: {len(chapters)}  files: {len(out_chapters)}")
    for c in chapters:
        if c["start"] not in pages:
            print(f"  !! chapter start {c['start']} missing", file=sys.stderr)
    with (args.outdir / "report.tsv").open("w", encoding="utf-8") as f:
        for p, removed, first in page_report:
            f.write(f"{p}\t{' | '.join(removed)}\t{first}\n")
    (args.outdir / "markers.tsv").write_text("\n".join(marker_log) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
