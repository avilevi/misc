# ebook_from_photos

Turn a book that is open in a phone reader app into a proper right-to-left
EPUB 3. Built for the עברית (Hebrew ebook store) Android reader,
`com.yit.evritViewer`, whose books cannot be exported.

The reader draws each chapter in a WebView, and Android exposes that WebView to
accessibility: `uiautomator dump` returns **one node per paragraph**, with the
text exactly as printed — nikud included, inline runs re-joined, paragraph
boundaries intact. So the book is read off the screen as structured text, not
photographed and OCR'd. The cover is the one thing taken from a screenshot.

## Pipeline

1. **Capture** (`capture.py`) — swipes through the book page by page, dumping
   each page's accessibility tree to `capture/pages/pNNN.json`. A page with no
   text (the cover) is also screenshotted to `capture/shots/`. Resumable, one
   page per swipe, and it stops the moment the reader leaves the foreground.
2. **Structure** (`toc.json`) — the printed table of contents typed out. Its
   page numbers are the reader's own page numbers, which is verified against
   the reader's "pages left in this chapter" label.
3. **Assemble** (`assemble.py`) — groups the dumps into chapters. The
   reader exposes the *whole chapter* on every one of its pages, so every
   page's block list is compared and must agree; running headers and the
   chapter's title block are removed, short standalone lines become
   sub-headings, and `* * *` becomes a centred separator. Emits
   `build/chapters/NNN.txt` plus `build/manifest.json`.
4. **Cover** (`make_cover.py`) — crops the cover image out of the page-0
   screenshot by its colour.
5. **Build** (`build_epub.py`) — EPUB 3, RTL spine, three-level navigation
   (parts → chapters → sub-headings) with a matching NCX, inlined CSS.
6. **Check** (`check_epub.py`) — zip/mimetype rules, XML well-formedness,
   manifest and nav-link consistency, word counts.

## Usage

```bash
# the book must be open in the reader, phone reachable over adb
python3 capture.py --serial 192.168.31.138:46647 --start 0 --end 187

python3 assemble.py                # writes build/chapters and build/manifest.json
python3 make_cover.py capture/shots/p000.png -o capture/cover.png

# add "cover": "capture/cover.png" to build/manifest.json (assemble leaves it out)
python3 build_epub.py build/manifest.json -o מהפכת_הקשב.epub
python3 check_epub.py מהפכת_הקשב.epub
```

`python3 -I` is worth adding on this machine: the shell's working directory can
sit inside a directory full of other scripts.

## Notes and traps

- **The reader's pagination equals the print page numbers** in this book
  (chapter 2 starts on page 30 both in the TOC popup and in the page counter).
  If a book paginates differently, the TOC numbers must be adjusted before
  `assemble.py`; the per-page `_idParaDest` blocks will show where chapters
  really start.
- **A back-swipe on the cover closes the book** and returns to the library.
  `capture.py` swipes one page at a time and checks the counter after every
  swipe so it never overshoots.
- **`uiautomator` intermittently exits non-zero** ("could not get idle state");
  the capture retries rather than aborting.
- **Pages with no text are usually real** (part titles, blank versos) — but a
  dump taken mid page-turn comes back empty too, so an empty dump is taken
  twice before it is believed.
- The text is read from the rendered page through accessibility; the app's
  files and any DRM machinery are never touched, and nothing is decrypted.
