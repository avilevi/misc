#!/usr/bin/env python3
"""Build a right-to-left EPUB from a JSON manifest of parts and chapters.

Manifest shape:
    {
      "title": "...", "author": "...",
      "cover": "/path/to/cover.png",          # optional
      "parts": [
        {"title": "book/part title",
         "chapters": [{"title": "chapter title", "file": "/path/to/text.txt"}, ...]}
      ]
    }

A chapter text file holds paragraphs separated by blank lines. A line of the
form "#M <text>" is a centered section marker (the Hebrew letters in this book);
"#H <text>" is a centered sub-heading; any other non-blank line is a paragraph.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import html
import json
import mimetypes
import re
import uuid
import zipfile
from pathlib import Path

CSS = """\
body {
  font-family: "Frank Ruehl CLM", "David CLM", "Times New Roman", serif;
  font-size: 0.85em;
  line-height: 1.38;
  text-align: justify;
  margin: 0 5%;
}
h1 { text-align: center; font-size: 1.45em; margin: 2em 0 1em; }
h2 { text-align: center; font-size: 1.15em; margin: 1.1em 0 0.7em; }
h3 { text-align: center; font-size: 1em; margin: 1em 0 0.6em; }
p { margin: 0; text-indent: 1.5em; }
h1 + p, h2 + p, h3 + p, .chapternum + p { text-indent: 0; }
.chapternum { text-align: center; margin: 1em 0; font-size: 1em; }
.verse { text-align: center; text-indent: 0; margin: 0.15em 0; }
.parttitle { margin-top: 30%; }
.titlepage { text-align: center; margin-top: 25%; }
.titlepage .booktitle { font-size: 2em; font-weight: bold; }
.titlepage .author { font-size: 1.2em; margin-top: 1.5em; }
.cover { text-align: center; margin: 0; padding: 0; }
.cover img { max-width: 100%; max-height: 100%; }
"""

TITLEPAGE = """\
<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="he" lang="he" dir="rtl">
<head><title>{title}</title><style type="text/css">{css}</style></head>
<body>
  <div class="titlepage">
    <div class="booktitle">{title}</div>
    <div class="author">{author}</div>
  </div>
</body>
</html>
"""

COVER = """\
<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="he" lang="he" dir="rtl">
<head><title>{title}</title><style type="text/css">{css}</style></head>
<body>
  <div class="cover"><img src="../images/cover{ext}" alt="{title}"/></div>
</body>
</html>
"""

CHAPTER = """\
<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="he" lang="he" dir="rtl">
<head><title>{title}</title><style type="text/css">{css}</style></head>
<body>
{body}
</body>
</html>
"""

NAV = """\
<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"
      xml:lang="he" lang="he" dir="rtl">
<head><title>תוכן העניינים</title><style type="text/css">{css}</style></head>
<body>
  <nav epub:type="toc" id="toc">
    <h1>תוכן העניינים</h1>
    <ol>
{items}
    </ol>
  </nav>
</body>
</html>
"""

NCX = """\
<?xml version="1.0" encoding="utf-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1" xml:lang="he">
  <head>
    <meta name="dtb:uid" content="{bookid}"/>
    <meta name="dtb:depth" content="3"/>
    <meta name="dtb:totalPageCount" content="0"/>
    <meta name="dtb:maxPageNumber" content="0"/>
  </head>
  <docTitle><text>{title}</text></docTitle>
  <docAuthor><text>{author}</text></docAuthor>
  <navMap>
{points}
  </navMap>
</ncx>
"""

CONTAINER = """\
<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""


def render_text(text: str, marker_ids: list[str] | None = None) -> str:
    ids = iter(marker_ids or [])
    parts = []
    for chunk in re.split(r"\n\s*\n", text.strip()):
        chunk = chunk.strip()
        if not chunk:
            continue
        for line in chunk.splitlines():
            line = line.strip()
            if not line:
                continue
            if line.startswith("#M "):
                mid = next(ids, None)
                anchor = f' id="{mid}"' if mid else ""
                parts.append(
                    f'<p class="chapternum"{anchor}>{html.escape(line[3:].strip())}</p>'
                )
            elif line.startswith("#H "):
                parts.append(f"<h3>{html.escape(line[3:].strip())}</h3>")
            elif line.startswith("#V "):
                parts.append(f'<p class="verse">{html.escape(line[3:].strip())}</p>')
            else:
                parts.append(f"<p>{html.escape(' '.join(line.split()))}</p>")
    return "\n".join(parts)


def image_type(path: Path) -> tuple[str, str]:
    """Return (extension, media type) from the bytes, not the filename.

    Google Takeout screenshots are often JPEG data inside a .png name.
    """
    head = path.read_bytes()[:12]
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png", "image/png"
    if head.startswith(b"\xff\xd8\xff"):
        return ".jpg", "image/jpeg"
    if head.startswith(b"GIF87a") or head.startswith(b"GIF89a"):
        return ".gif", "image/gif"
    mt = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
    return path.suffix.lower() or "", mt


def load_manifest(path: Path) -> dict:
    m = json.loads(path.read_text(encoding="utf-8"))
    for pi, part in enumerate(m["parts"], 1):
        part["_id"] = f"part-{pi}"
        for ci, ch in enumerate(part.get("chapters", []), 1):
            ch["_path"] = Path(ch["file"])
            if not ch["_path"].is_file():
                raise SystemExit(f"missing chapter file: {ch['file']}")
    return m


def build(manifest_path: Path, out: Path) -> None:
    m = load_manifest(manifest_path)
    title, author = m["title"], m["author"]
    bookid = m.get("bookid") or "urn:uuid:" + str(
        uuid.uuid5(uuid.NAMESPACE_URL, f"{title}|{author}")
    )
    modified = _dt.datetime.now(_dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    # assign a global file index and render each chapter
    chapters = []
    for part in m["parts"]:
        for ch in part["chapters"]:
            gi = len(chapters) + 1
            ch["_href"] = f"text/chapter-{gi:04d}.xhtml"
            ch["_id"] = f"ch-{gi}"
            chapters.append((part, ch))

    for part, ch in chapters:
        body = []
        if ch is part["chapters"][0]:
            body.append(
                f'<h1 class="parttitle" id="{part["_id"]}">{html.escape(part["title"])}</h1>'
            )
            ch["_anchor"] = part["_id"]
        if ch.get("title"):
            body.append(f'<h2 id="{ch["_id"]}">{html.escape(ch["title"])}</h2>')
        elif "_anchor" not in ch:
            ch["_anchor"] = ch["_id"]
            body.append(f'<span id="{ch["_id"]}"/>')
        text = ch["_path"].read_text(encoding="utf-8")
        ch["_sections"] = [
            {"letter": line[3:].strip(), "id": f'sec-{ch["_id"]}-{n}'}
            for n, line in enumerate(
                (l for l in text.splitlines() if l.startswith("#M ")), 1
            )
        ]
        body.append(render_text(text, [s["id"] for s in ch["_sections"]]))
        page_title = ch.get("title") or part["title"]
        ch["_xhtml"] = CHAPTER.format(
            title=html.escape(page_title), css=CSS, body="\n".join(body)
        )

    # nav: parts, chapters, and each chapter's printed section letters
    nav_parts = []
    for part in m["parts"]:
        first = part["chapters"][0]
        kids = []
        for c in part["chapters"]:
            secs = "\n".join(
                f'            <li><a href="{c["_href"]}#{s["id"]}">{html.escape(s["letter"])}</a></li>'
                for s in c.get("_sections", [])
            )
            if c.get("title"):
                entry = f'        <li><a href="{c["_href"]}#{c["_id"]}">{html.escape(c["title"])}</a>'
                if secs:
                    entry += f"\n          <ol>\n{secs}\n          </ol>\n        "
                entry += "</li>"
                kids.append(entry)
            elif secs:
                # an untitled opening chapter: its sections sit under the part
                kids.append(secs)
        entry = f'      <li><a href="{first["_href"]}#{part["_id"]}">{html.escape(part["title"])}</a>'
        if kids:
            entry += "\n        <ol>\n" + "\n".join(kids) + "\n        </ol>\n      "
        entry += "</li>"
        nav_parts.append(entry)

    # ncx, three levels: part -> chapter -> printed section letter
    def indent(text: str, spaces: int) -> str:
        pad = " " * spaces
        return "\n".join(pad + line for line in text.splitlines())

    def section_point(c: dict, s: dict, order: int) -> str:
        return (
            f'<navPoint id="np-{order}" playOrder="{order}">\n'
            f'  <navLabel><text>{html.escape(s["letter"])}</text></navLabel>\n'
            f'  <content src="{c["_href"]}#{s["id"]}"/>\n'
            f'</navPoint>'
        )

    points = []
    order = 0
    for part in m["parts"]:
        order += 1
        part_order = order  # the parent must keep the earlier number
        kids = []
        for c in part["chapters"]:
            secs = c.get("_sections", [])
            if not c.get("title"):
                for s in secs:
                    order += 1
                    kids.append(section_point(c, s, order))
                continue
            order += 1
            chapter_order = order
            sec_points = []
            for s in secs:
                order += 1
                sec_points.append(section_point(c, s, order))
            inner = ""
            if sec_points:
                inner = "\n" + indent("\n".join(sec_points), 2) + "\n"
            kids.append(
                f'<navPoint id="np-{chapter_order}" playOrder="{chapter_order}">\n'
                f'  <navLabel><text>{html.escape(c["title"])}</text></navLabel>\n'
                f'  <content src="{c["_href"]}#{c["_id"]}"/>{inner}</navPoint>'
            )
        inner = "\n" + indent("\n".join(kids), 2) + "\n" if kids else ""
        points.append(
            f'<navPoint id="np-{part_order}" playOrder="{part_order}">\n'
            f'  <navLabel><text>{html.escape(part["title"])}</text></navLabel>\n'
            f'  <content src="{part["chapters"][0]["_href"]}#{part["_id"]}"/>{inner}</navPoint>'
        )

    manifest_items = "\n".join(
        f'    <item id="chapter-{i}" href="{ch["_href"]}" media-type="application/xhtml+xml"/>'
        for i, (_p, ch) in enumerate(chapters, 1)
    )
    spine_items = "\n".join(
        f'    <itemref idref="chapter-{i}"/>' for i in range(1, len(chapters) + 1)
    )

    cover = m.get("cover")
    cover_ext = ""
    cover_item = ""
    cover_spine = ""
    if cover:
        cpath = Path(cover)
        ext, mt = image_type(cpath)
        cover_ext = ext
        cover_item = f'    <item id="cover-image" href="images/cover{ext}" media-type="{mt}" properties="cover-image"/>\n' \
                     f'    <item id="cover" href="text/cover.xhtml" media-type="application/xhtml+xml"/>\n'
        cover_spine = '    <itemref idref="cover"/>\n'

    opf = f"""\
<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid"
         xml:lang="he" dir="rtl">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="bookid">{bookid}</dc:identifier>
    <dc:title>{html.escape(title)}</dc:title>
    <dc:creator>{html.escape(author)}</dc:creator>
    <dc:language>he</dc:language>
    <meta property="dcterms:modified">{modified}</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
    <item id="css" href="style.css" media-type="text/css"/>
    <item id="titlepage" href="text/titlepage.xhtml" media-type="application/xhtml+xml"/>
{cover_item}{manifest_items}
  </manifest>
  <spine toc="ncx" page-progression-direction="rtl">
{cover_spine}    <itemref idref="titlepage"/>
{spine_items}
  </spine>
</package>
"""

    out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(out, "w") as zf:
        zf.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        zf.writestr("META-INF/container.xml", CONTAINER, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/content.opf", opf, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr(
            "OEBPS/nav.xhtml",
            NAV.format(css=CSS, items="\n".join(nav_parts)),
            compress_type=zipfile.ZIP_DEFLATED,
        )
        zf.writestr(
            "OEBPS/toc.ncx",
            NCX.format(
                bookid=bookid,
                title=html.escape(title),
                author=html.escape(author),
                points="\n".join(points),
            ),
            compress_type=zipfile.ZIP_DEFLATED,
        )
        zf.writestr("OEBPS/style.css", CSS, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr(
            "OEBPS/text/titlepage.xhtml",
            TITLEPAGE.format(title=html.escape(title), author=html.escape(author), css=CSS),
            compress_type=zipfile.ZIP_DEFLATED,
        )
        if cover:
            zf.writestr(
                "OEBPS/text/cover.xhtml",
                COVER.format(title=html.escape(title), css=CSS, ext=cover_ext),
                compress_type=zipfile.ZIP_DEFLATED,
            )
            zf.write(cpath, f"OEBPS/images/cover{cover_ext}", compress_type=zipfile.ZIP_STORED)
        for _part, ch in chapters:
            zf.writestr("OEBPS/" + ch["_href"], ch["_xhtml"], compress_type=zipfile.ZIP_DEFLATED)

    print(f"{out}  ({len(m['parts'])} part(s), {len(chapters)} chapter(s))")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("manifest", type=Path)
    ap.add_argument("-o", "--output", type=Path, required=True)
    args = ap.parse_args()
    build(args.manifest, args.output)


if __name__ == "__main__":
    main()
