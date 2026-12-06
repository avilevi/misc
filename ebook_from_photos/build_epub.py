#!/usr/bin/env python3
"""Build a right-to-left EPUB 3 from the manifest produced by assemble.py.

Manifest: {"title", "subtitle", "author", "language", "cover"?, "parts": [
    {"title": str|null, "chapters": [
        {"title": str|null, "file": path, "kind": "chapter"|"front"}]}]}

Chapter files hold paragraphs separated by blank lines. `#S text` is a
sub-heading, `#V text` a centred line (the book's * * * separators).
A part with a title gets its own title page before its first chapter; a part
with a null title contributes its chapters directly to the top of the TOC.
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
h2 { text-align: center; font-size: 1.25em; margin: 2em 0 1em; }
h3 { text-align: center; font-weight: bold; font-size: 1em; margin: 1.4em 0 0.7em; }
p { margin: 0; text-indent: 1.5em; }
h1 + p, h2 + p, h3 + p { text-indent: 0; }
.verse { text-align: center; text-indent: 0; margin: 0.8em 0; }
sup { font-size: 0.72em; line-height: 0; }
.parttitle { margin-top: 30%; }
.titlepage { text-align: center; margin-top: 25%; }
.titlepage .booktitle { font-size: 2em; font-weight: bold; }
.titlepage .subtitle { font-size: 1.1em; margin-top: 0.6em; }
.titlepage .author { font-size: 1.2em; margin-top: 1.5em; }
.cover { text-align: center; margin: 0; padding: 0; }
.cover img { max-width: 100%; max-height: 100%; }
.copyright { font-size: 0.8em; text-align: center; }
.copyright p { text-indent: 0; margin: 0.35em 0; }
.dedication { text-align: center; margin-top: 30%; }
.dedication p { text-indent: 0; margin: 0.5em 0; }
.dedication hr { width: 25%; margin: 1.2em auto; border: 0; border-top: 1px solid #333; }
.notes { font-size: 0.9em; }
.notes p { text-indent: 0; margin: 0.25em 0; }
"""

XHTML = """\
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


def render_text(text: str) -> str:
    parts = []
    for chunk in re.split(r"\n\s*\n", text.strip()):
        chunk = chunk.strip()
        if not chunk:
            continue
        for line in chunk.splitlines():
            line = line.strip()
            if not line:
                continue
            if line.startswith("#S "):
                parts.append(f"<h3>{html.escape(line[3:].strip())}</h3>")
            elif line.startswith("#V "):
                parts.append(f'<p class="verse">{html.escape(line[3:].strip())}</p>')
            elif line == "#R":
                parts.append("<hr/>")
            else:
                t = " ".join(line.split())
                esc = html.escape(t)
                # endnote markers arrive as plain digits glued to the sentence
                esc = re.sub(
                    r"(?<=[.״?!)\],;])(?<!\d,)(\d{1,3})(?=\s|$)",
                    r"<sup>\1</sup>", esc,
                )
                esc = re.sub(r"(?<=&quot;)(\d{1,3})(?=\s|$)", r"<sup>\1</sup>", esc)
                # and one marker glued straight to a Hebrew word
                esc = re.sub(r"(?<=[א-ת])(\d{1,2})(?=\s|$)", r"<sup>\1</sup>", esc)
                parts.append(f"<p>{esc}</p>")
    return "\n".join(parts)


def image_type(path: Path) -> tuple[str, str]:
    head = path.read_bytes()[:12]
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png", "image/png"
    if head.startswith(b"\xff\xd8\xff"):
        return ".jpg", "image/jpeg"
    return (
        path.suffix.lower(),
        mimetypes.guess_type(path.name)[0] or "application/octet-stream",
    )


def build(manifest_path: Path, out: Path) -> None:
    m = json.loads(manifest_path.read_text(encoding="utf-8"))
    title, author = m["title"], m["author"]
    subtitle = m.get("subtitle") or ""
    bookid = m.get("bookid") or "urn:uuid:" + str(
        uuid.uuid5(uuid.NAMESPACE_URL, f"{title}|{author}")
    )
    modified = _dt.datetime.now(_dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    docs: list[dict] = []

    def add_doc(title_: str | None, body_html: str, nav_title: str | None = "__auto__") -> dict:
        i = len(docs) + 1
        doc = {
            "id": f"doc-{i}",
            "href": f"text/{i:04d}.xhtml",
            "title": title_ or "",
            "nav_title": (title_ or "") if nav_title == "__auto__" else (nav_title or ""),
            "xhtml": XHTML.format(
                title=html.escape(title_ or ""), css=CSS, body=body_html
            ),
        }
        docs.append(doc)
        return doc

    title_body = (
        '<div class="titlepage">'
        f'<div class="booktitle">{html.escape(title)}</div>'
        + (f'<div class="subtitle">{html.escape(subtitle)}</div>' if subtitle else "")
        + f'<div class="author">{html.escape(author)}</div>'
        "</div>"
    )
    add_doc(title, title_body)

    cover = m.get("cover")
    if cover:
        ext, _mt = image_type(Path(cover))
        add_doc(
            title,
            f'<div class="cover"><img src="../images/cover{ext}" '
            f'alt="{html.escape(title)}"/></div>',
        )

    structure = []  # (part_meta, part_doc | None, [chapter_docs])
    for part in m["parts"]:
        part_doc = None
        if part.get("title"):
            part_doc = add_doc(
                part["title"],
                f'<h1 class="parttitle">{html.escape(part["title"])}</h1>',
            )
        chapter_docs = []
        for ch in part["chapters"]:
            body = []
            if ch.get("title"):
                body.append(f"<h2>{html.escape(ch['title'])}</h2>")
            text = Path(ch["file"]).read_text(encoding="utf-8")
            body.append(render_text(text))
            body_html = "\n".join(body)
            if ch.get("kind") == "front":
                body_html = f'<div class="copyright">\n{body_html}\n</div>'
            elif ch.get("kind") == "dedication":
                body_html = f'<div class="dedication">\n{body_html}\n</div>'
            elif ch.get("kind") == "notes":
                body_html = f'<div class="notes">\n{body_html}\n</div>'
            chapter_docs.append(
                add_doc(
                    ch.get("title")
                    or {"front": "הזכויות", "dedication": "הקדשה"}.get(ch.get("kind"))
                    or part.get("title"),
                    body_html,
                    nav_title=ch.get("title"),
                )
            )
        structure.append((part, part_doc, chapter_docs))

    # navigation: parts with a title group their chapters; untitled parts are
    # flattened into the top level
    nav_items = []
    points = []
    order = 0
    for part, part_doc, chapter_docs in structure:
        if part_doc is not None:
            order += 1
            part_order = order
            kids_nav = []
            kid_points = []
            for chdoc in chapter_docs:
                if not chdoc["nav_title"]:
                    continue
                order += 1
                kid_order = order
                kids_nav.append(
                    f'            <li><a href="{chdoc["href"]}">'
                    f'{html.escape(chdoc["nav_title"])}</a></li>'
                )
                kid_points.append(
                    f'  <navPoint id="np-{kid_order}" playOrder="{kid_order}">\n'
                    f'    <navLabel><text>{html.escape(chdoc["nav_title"])}</text></navLabel>\n'
                    f'    <content src="{chdoc["href"]}"/>\n'
                    f"  </navPoint>"
                )
            nav_items.append(
                f'        <li><a href="{part_doc["href"]}">'
                f'{html.escape(part_doc["title"])}</a>\n'
                f"          <ol>\n" + "\n".join(kids_nav) + "\n          </ol>\n        </li>"
            )
            points.append(
                f'<navPoint id="np-{part_order}" playOrder="{part_order}">\n'
                f'  <navLabel><text>{html.escape(part_doc["title"])}</text></navLabel>\n'
                f'  <content src="{part_doc["href"]}"/>\n'
                + "\n".join(kid_points)
                + "\n</navPoint>"
            )
        else:
            for chdoc in chapter_docs:
                if not chdoc["nav_title"]:
                    continue  # untitled front matter stays out of the TOC
                order += 1
                nav_items.append(
                    f'        <li><a href="{chdoc["href"]}">'
                    f'{html.escape(chdoc["nav_title"])}</a></li>'
                )
                points.append(
                    f'<navPoint id="np-{order}" playOrder="{order}">\n'
                    f'  <navLabel><text>{html.escape(chdoc["nav_title"])}</text></navLabel>\n'
                    f'  <content src="{chdoc["href"]}"/>\n'
                    f"</navPoint>"
                )

    manifest_items = "\n".join(
        f'    <item id="{d["id"]}" href="{d["href"]}" '
        f'media-type="application/xhtml+xml"/>'
        for d in docs
    )
    spine_items = "\n".join(f'    <itemref idref="{d["id"]}"/>' for d in docs)

    cover_item = ""
    if cover:
        ext, mt = image_type(Path(cover))
        cover_item = (
            f'    <item id="cover-image" href="images/cover{ext}" '
            f'media-type="{mt}" properties="cover-image"/>\n'
        )

    publisher_line = (
        f'    <dc:publisher>{html.escape(m["publisher"])}</dc:publisher>\n'
        if m.get("publisher") else ""
    )
    date_line = (
        f'    <dc:date>{html.escape(m["date"])}</dc:date>\n' if m.get("date") else ""
    )

    opf = f"""\
<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid"
         xml:lang="he" dir="rtl">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="bookid">{bookid}</dc:identifier>
    <dc:title>{html.escape(title)}</dc:title>
    <dc:creator>{html.escape(author)}</dc:creator>
    <dc:language>{m.get("language", "he")}</dc:language>
{publisher_line}{date_line}    <meta property="dcterms:modified">{modified}</meta>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
    <item id="css" href="style.css" media-type="text/css"/>
{cover_item}{manifest_items}
  </manifest>
  <spine toc="ncx" page-progression-direction="rtl">
{spine_items}
  </spine>
</package>
"""

    out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(out, "w") as zf:
        zf.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        zf.writestr(
            "META-INF/container.xml", CONTAINER, compress_type=zipfile.ZIP_DEFLATED
        )
        zf.writestr("OEBPS/content.opf", opf, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr(
            "OEBPS/nav.xhtml",
            NAV.format(css=CSS, items="\n".join(nav_items)),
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
        for d in docs:
            zf.writestr("OEBPS/" + d["href"], d["xhtml"], compress_type=zipfile.ZIP_DEFLATED)
        if cover:
            ext, _mt = image_type(Path(cover))
            zf.write(Path(cover), f"OEBPS/images/cover{ext}", compress_type=zipfile.ZIP_STORED)
    print(f"{out}  ({len(docs)} documents, {len(m['parts'])} parts)")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("manifest", type=Path)
    ap.add_argument("-o", "--output", type=Path, required=True)
    args = ap.parse_args()
    build(args.manifest, args.output)


if __name__ == "__main__":
    main()
