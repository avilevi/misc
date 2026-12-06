#!/usr/bin/env python3
"""Assemble chapter texts from the reader's per-page accessibility dumps.

Input:  capture/pages/pNNN.json (from capture.py) plus toc.json, which holds
        the printed table of contents (its page numbers are the reader's page
        numbers — verified against the pages-left-in-chapter counter).
Output: build/chapters/NNN.txt and build/manifest.json for build_epub.py.

The reader re-exposes the whole chapter-so-far on every page of that chapter,
so a chapter's text is the longest block list seen anywhere between its first
page and the page before the next chapter. Chapter boundaries are the toc.json
page numbers; the assembled text is checked against every page's list — each
must be a prefix of the chapter text, and no chapter may contain a second
`_idParaDest` block (which would mean the next chapter leaked in).
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).parent
PAGES = ROOT / "capture" / "pages"
BUILD = ROOT / "build"
BOOK_TITLE = "מהפכת הקשב"
LAST_PAGE = 187


def norm(s: str) -> str:
    return re.sub(r"\s+", " ", s).strip()


def key(s: str) -> str:
    """Comparison form: whitespace collapsed, Hebrew and ASCII quotes unified."""
    return norm(s).replace("'", "׳").replace('"', "״")


def load_pages() -> dict[int, dict]:
    pages = {}
    for f in sorted(PAGES.glob("p*.json")):
        d = json.loads(f.read_text(encoding="utf-8"))
        pages[d["page"]] = d
    return pages


def flatten(toc: dict) -> list[dict]:
    out = []
    for pi, part in enumerate(toc["parts"]):
        for ch in part["chapters"]:
            out.append(
                {
                    "title": ch["title"],
                    "page": ch["page"],
                    "kind": ch.get("kind", "chapter"),
                    "part": part["title"],
                    "part_index": pi,
                }
            )
    out.sort(key=lambda c: c["page"])
    return out


def chapter_text(blocks: list[dict], title: str | None, kind: str = "chapter"
                 ) -> tuple[list[str], list[str], str | None]:
    """Return (lines for the chapter file, heading candidates, title)."""
    if kind == "dedication":
        # the dedication page arrives as one merged block: the dedication,
        # then a rule, then a psalm quoted with its source
        t = norm("".join(b["text"] for b in blocks))
        i, j = t.find('"'), t.rfind('"')
        if i > 0 and j > i:
            return (
                ["#V " + t[:i].strip(), "#R",
                 "#V " + t[i + 1:j].strip(), "#V " + t[j + 1:].strip()],
                [], None,
            )
    body = [(norm(b["text"]), b["rid"]) for b in blocks]
    # running header(s) at the top: the book title, or a part title when the
    # chosen page is a continuation page inside a part
    while body and (
        key(body[0][0]) == key(BOOK_TITLE)
        or (len(body[0][0]) <= 40 and key(body[0][0]).startswith("חלק "))
    ):
        body.pop(0)
    # the chapter's own title: the block the reader marks as a paragraph
    # destination, whatever spelling the TOC popup used
    if body and body[0][1].startswith("_idParaDest"):
        title = body[0][0]
        body.pop(0)
    elif title and body and key(body[0][0]) == key(title):
        body.pop(0)
    lines, heads = [], []
    for t, _rid in body:
        if not t:
            continue
        if t == "* * *" or re.fullmatch(r"[\*∗]\s*[\*∗]\s*[\*∗]", t):
            lines.append("#V * * *")
        elif kind == "notes" and re.match(r"^(חלק|פרק) ", t) and len(t) <= 40:
            # the endnotes are grouped under part and chapter titles
            lines.append(f"#S {t}")
            heads.append(t)
        elif kind not in ("notes", "front") and is_heading(t):
            lines.append(f"#S {t}")
            heads.append(t)
        else:
            lines.append(t)
    return lines, heads, title


def is_heading(t: str) -> bool:
    if len(t) > 70:
        return False
    if t[0] in "([\"״'’":
        return False
    if re.match(r"^[\d#*]+$", t):
        return False
    tt = t.rstrip('"״\'’')
    if not tt:
        return False
    if tt.endswith("?"):
        # sub-headings may be questions ("האם טכנולוגיה היא קדמה?") but a
        # quoted line of dialogue ("אז שאל אותי: ... ?") is not one
        return ":" not in t
    return tt[-1] not in ".!:;,־"


def is_header(t: str) -> bool:
    return key(t) == key(BOOK_TITLE) or (
        len(norm(t)) <= 40 and key(t).startswith("חלק ")
    )


def strip_headers(t: list[str]) -> list[str]:
    t = list(t)
    while t and is_header(t[0]):
        t.pop(0)
    return t


def main() -> None:
    toc = json.loads((ROOT / "toc.json").read_text(encoding="utf-8"))
    pages = load_pages()
    missing = [p for p in range(LAST_PAGE + 1) if p not in pages]
    if missing:
        print(f"WARNING: {len(missing)} pages missing from capture: {missing[:20]}")
    chapters = flatten(toc)
    BUILD.mkdir(exist_ok=True)
    (BUILD / "chapters").mkdir(exist_ok=True)

    manifest = {
        "title": toc["title"],
        "subtitle": toc.get("subtitle", ""),
        "author": toc["author"],
        "language": toc.get("language", "he"),
        "publisher": toc.get("publisher", ""),
        "date": toc.get("date", ""),
        "parts": [],
    }
    cover = ROOT / "capture" / "cover.png"
    if cover.exists():
        manifest["cover"] = str(cover)
    heading_report = []
    borderline = []
    problems = []
    parts_by_index = {}

    for i, ch in enumerate(chapters):
        start = ch["page"]
        end = (chapters[i + 1]["page"] - 1) if i + 1 < len(chapters) else LAST_PAGE
        best, best_page = [], None
        for p in range(start, end + 1):
            d = pages.get(p)
            if not d:
                continue
            if len(d["blocks"]) > len(best):
                best, best_page = d["blocks"], p

        if not best:
            problems.append(f"chapter {ch['title']!r}: no text on pages {start}-{end}")
            continue

        texts = [b["text"] for b in best]
        # every page's list must be a prefix of the chosen text
        stripped = strip_headers(texts)

        def is_part_page(t: list[str]) -> bool:
            return len(t) == 1 and norm(t[0]).startswith("חלק ")

        for p in range(start, end + 1):
            d = pages.get(p)
            if not d or not d["blocks"]:
                continue
            raw = [b["text"] for b in d["blocks"]]
            if is_part_page(raw):
                continue  # a part title page sitting after the last chapter
            t = strip_headers(raw)
            if len(t) > len(stripped):
                problems.append(
                    f"chapter {ch['title']!r}: page {p} has more blocks "
                    f"({len(t)}) than the chosen page {best_page} ({len(stripped)})"
                )
            for a, b in zip(t, stripped):
                if norm(a) != norm(b):
                    problems.append(
                        f"chapter {ch['title']!r}: page {p} diverges from page "
                        f"{best_page} at a block — chapter text is not a stable prefix"
                    )
                    break

        header_count = len(texts) - len(stripped)
        extra_titles = [
            b["rid"] for b in best[header_count + 1:]
            if b["rid"].startswith("_idParaDest")
        ]
        if extra_titles:
            problems.append(
                f"chapter {ch['title']!r}: extra _idParaDest blocks {extra_titles} — "
                "the next chapter may have leaked in"
            )

        lines, heads, title = chapter_text(best, ch["title"], ch["kind"])
        ch["title"] = title
        name = f"{i + 1:03d}.txt"
        (BUILD / "chapters" / name).write_text("\n\n".join(lines), encoding="utf-8")
        heading_report.append((ch["title"], heads))
        for t, rid in [(norm(b["text"]), b["rid"]) for b in best]:
            if not rid.startswith("_idParaDest") and 0 < len(t) <= 70 and is_heading(t) is False:
                if t != "* * *":
                    borderline.append((ch["title"], t))

        part = parts_by_index.get(ch["part_index"])
        if part is None:
            part = {"title": ch["part"], "chapters": []}
            parts_by_index[ch["part_index"]] = part
            # chapters are visited in page order, so parts are first seen in
            # the order their first chapter is reached — toc order
            manifest["parts"].append(part)
        part["chapters"].append(
            {"title": ch["title"], "file": str(BUILD / "chapters" / name),
             "kind": ch["kind"], "pages": [start, end], "source_page": best_page}
        )
        print(f"{name}  pages {start:3d}-{end:3d}  {len(lines):3d} blocks  {ch['title']}")

    (BUILD / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=1), encoding="utf-8"
    )
    with (BUILD / "headings.txt").open("w", encoding="utf-8") as f:
        for title, heads in heading_report:
            f.write(f"== {title}\n")
            for h in heads:
                f.write(f"   {h}\n")
    with (BUILD / "borderline.txt").open("w", encoding="utf-8") as f:
        f.write("# short blocks NOT taken as headings — check for missed ones\n")
        for title, t in borderline:
            f.write(f"== {title}\n   {t}\n")

    print(f"\n{len(problems)} problem(s)")
    for p in problems:
        print("  -", p)
    if problems:
        sys.exit(1)


if __name__ == "__main__":
    main()
