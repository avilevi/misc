#!/usr/bin/env python3
"""Structural checks on the built EPUB — no epubcheck needed.

Checks the zip rules (mimetype first and stored), that every XML document is
well-formed, that every OPF manifest item exists and every XHTML document is
in the manifest at least once, that nav/NCX links resolve, and prints a word
count per document.
"""

from __future__ import annotations

import re
import sys
import zipfile
import xml.etree.ElementTree as ET
from pathlib import Path

OPF_NS = "http://www.idpf.org/2007/opf"
DC_NS = "http://purl.org/dc/elements/1.1/"


def main(path: Path) -> int:
    bad = 0
    z = zipfile.ZipFile(path)
    names = z.namelist()

    def fail(msg: str) -> None:
        nonlocal bad
        bad += 1
        print("FAIL:", msg)

    if names[0] != "mimetype":
        fail("mimetype is not the first entry")
    elif z.getinfo("mimetype").compress_type != zipfile.ZIP_STORED:
        fail("mimetype is compressed")
    elif z.read("mimetype") != b"application/epub+zip":
        fail("mimetype has the wrong content")

    for n in names:
        if n.endswith((".xhtml", ".opf", ".ncx", ".xml")):
            try:
                ET.fromstring(z.read(n))
            except ET.ParseError as e:
                fail(f"not well-formed: {n}: {e}")

    opf = ET.fromstring(z.read("OEBPS/content.opf"))
    items = {}
    for item in opf.iter(f"{{{OPF_NS}}}item"):
        items[item.get("id")] = item.get("href")
    for iid, href in items.items():
        if f"OEBPS/{href}" not in names:
            fail(f"manifest item {iid} -> {href} is missing from the zip")

    spine = [e.get("idref") for e in opf.iter(f"{{{OPF_NS}}}itemref")]
    for idref in spine:
        if idref not in items:
            fail(f"spine references unknown item {idref}")

    xhtmls = [n for n in names if n.startswith("OEBPS/text/") and n.endswith(".xhtml")]
    manifest_xhtml = {f"OEBPS/{h}" for h in items.values() if h.endswith(".xhtml")}
    for n in xhtmls:
        if n not in manifest_xhtml:
            fail(f"{n} is not in the manifest")

    for doc in ("OEBPS/nav.xhtml", "OEBPS/toc.ncx"):
        root = ET.fromstring(z.read(doc))
        for el in root.iter():
            href = el.get("href") or (el.get("src") if el.tag.endswith("content") else None)
            if not href:
                continue
            target = href.split("#")[0]
            if not target:
                continue
            base = "OEBPS/" if doc != "OEBPS/nav.xhtml" else "OEBPS/"
            if f"{base}{target}" not in names:
                fail(f"{doc}: link to missing {target}")

    title = opf.find(f".//{{{DC_NS}}}title")
    author = opf.find(f".//{{{DC_NS}}}creator")
    words = 0
    print(f"title: {title.text if title is not None else '?'}"
          f"  author: {author.text if author is not None else '?'}")
    for n in sorted(xhtmls):
        root = ET.fromstring(z.read(n))
        text = " ".join(root.itertext())
        text = re.sub(r"\s+", " ", text).strip()
        wc = len(text.split())
        words += wc
        print(f"  {n.split('/')[-1]}  {wc:6d} words")
    print(f"total ~{words} words in {len(xhtmls)} documents")

    if bad:
        print(f"\n{bad} problem(s)")
        return 1
    print("\nOK")
    return 0


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1])))
