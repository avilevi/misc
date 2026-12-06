#!/usr/bin/env python3
"""Sanity-check an assembled book before building the EPUB."""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("manifest", type=Path)
    args = ap.parse_args()
    m = json.loads(args.manifest.read_text(encoding="utf-8"))

    total_chars = 0
    total_words = 0
    problems = 0
    for part in m["parts"]:
        for ch in part["chapters"]:
            p = Path(ch["file"])
            text = p.read_text(encoding="utf-8").strip()
            words = len(re.findall(r"[א-ת]+", text))
            total_chars += len(text)
            total_words += words
            label = ch["title"] or part["title"]
            if not text:
                print(f"EMPTY  {p.name}  {label}")
                problems += 1
                continue
            bad = [
                line
                for line in text.splitlines()
                if line.strip()
                and (
                    line.startswith("פרק ")
                    or line.startswith("ספר ")
                    or re.fullmatch(r"[\d\s.,]+", line.strip())
                    or len(line.strip()) < 4
                )
            ]
            if bad:
                print(f"SUSPECT {p.name}  {label}: {bad[:3]}")
                problems += 1
            if words < 50:
                print(f"SHORT  {p.name}  {label}: {words} words")
                problems += 1

    print(f"\n{total_words:,} words, {total_chars:,} characters, "
          f"{sum(len(p['chapters']) for p in m['parts'])} chapters, {problems} problem(s)")
    if problems:
        sys.exit(1)


if __name__ == "__main__":
    main()
