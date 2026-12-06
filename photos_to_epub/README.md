# photos_to_epub

Turns photographs or screenshots of a printed book into a right-to-left EPUB
with a real table of contents.

Built for one book in particular — Agnon's *תמול שלשום*, photographed page by
page — but the pipeline is general.

## Pipeline

1. **Sections** (`detect_sections.py`) — finds the printed section letters
   from the page images. A section starts with a single Hebrew letter (or two,
   e.g. יא) centred on its own line, with blank space above and below; the
   detector identifies that layout, numbers the markers sequentially inside
   each chapter (א, ב, ג, ...), and splits a chapter's opening page at its
   centred heading so late markers on the page stay with the previous chapter.
   OCR cannot be trusted for this: it reads ב as ג and drops some letters
   outright. Requires **Pillow** and **numpy** (`pip install pillow numpy`).
2. **OCR** (`ocr_pages.py`) — uploads each page image to Google Drive as a
   Google Doc (Drive runs OCR), exports it as plain text, and deletes the
   temporary doc. Results are cached per page index, so the run can be resumed.
   It reuses the `Google-Drive` remote's OAuth token from `~/.config/rclone/rclone.conf`.
3. **Assemble** (`assemble_book.py`) — strips the running header and page
   number (OCR sometimes repeats the header at the bottom of the page), joins
   lines into paragraphs, joins paragraphs across page boundaries, slices
   the text at the chapter start pages given in a structure file, and inserts
   the section markers from step 1 at their place in the text.
4. **Build** (`build_epub.py`) — renders the chapter files into an EPUB 3 with
   three-level navigation (parts → chapters → section letters), an NCX for
   older readers, a title page, and a cover. Section markers (`#M` lines)
   become centred paragraphs with anchors the navigation links to. Styles are
   inlined into every document so no reader can drop them.
5. **Correct** (`apply_corrections.py`) — applies an exact-text corrections
   table to the assembled chapter files, reporting how many times each rule
   matched.

## Usage

```bash
# find the printed section letters in the page images
python3 detect_sections.py structure.json images.list --archive pages.zip -o sections.tsv

# one line per image: index <TAB> timestamp <TAB> absolute path
python3 ocr_pages.py images.list ocr --start 5 --end 465

# structure.json lists parts and chapters with their printed start pages
python3 assemble_book.py structure.json ocr build \
    --sections sections.tsv --overrides overrides.tsv

python3 build_epub.py build/manifest.json -o book.epub

python3 apply_corrections.py corrections.tsv build/chapters
```

`epubcheck` is worth running on the result:

```bash
java -jar epubcheck.jar book.epub
```

## Notes

- **Page numbers are not used from OCR.** In this book the printed page number
  equals the image index (body starts at page 5); OCR misses the number on
  chapter-opening pages, so the index is the reliable key.
- **Chapter titles come from the printed table of contents**, not from OCR of
  the running headers. The headers are useful for cleaning but their spelling
  is less reliable.
- **Section letters are recovered from the images, not from OCR.** Google OCR
  turns ב into ג in this typeface and drops some markers entirely, so the
  letters are detected by their printed layout instead. The markers are
  numbered sequentially per chapter, which is also how they are printed.
- **`overrides.tsv` is for the rare marker the layout guess misplaces**: one
  row of `page<TAB>letter<TAB>first OCR line of the following paragraph`.
  The interpolation can land on the wrong paragraph when OCR exports a
  paragraph's short last line on its own line; the override pins it.
- Google's OCR confuses **ד and ר** in this typeface, drops occasional
  י/ו, and writes a final ם as ס. A correction pass is expected.
