#!/usr/bin/env python3
"""Apply exact-text corrections to assembled chapter files.

The corrections file is TSV, one per line:
    <wrong text>\t<right text>[\t<chapter file name, optional>]

Blank lines and lines starting with # are ignored. Each replacement is applied
to every chapter (or just the named one) and the number of hits is reported, so
a phrase that unexpectedly matches many places can be caught before it ships.
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("corrections", type=Path)
    ap.add_argument("chapters", type=Path)
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    rules = []
    for lineno, line in enumerate(args.corrections.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip() or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 2:
            sys.exit(f"{args.corrections}:{lineno}: need at least two fields")
        rules.append((parts[0], parts[1], parts[2] if len(parts) > 2 else None))

    totals = [0] * len(rules)
    files = sorted(args.chapters.glob("*.txt"))
    for f in files:
        text = f.read_text(encoding="utf-8")
        original = text
        for i, (old, new, only) in enumerate(rules):
            if only and only != f.name:
                continue
            n = text.count(old)
            if n:
                totals[i] += n
                text = text.replace(old, new)
        if text != original and not args.dry_run:
            f.write_text(text, encoding="utf-8")

    for (old, new, only), n in zip(rules, totals):
        mark = " " if n else "!"
        scope = f" [{only}]" if only else ""
        print(f"{mark} {n:4d}  {old!r} -> {new!r}{scope}")
    print(f"\n{sum(totals)} replacement(s) over {len(files)} chapter files"
          + (" (dry run)" if args.dry_run else ""))


if __name__ == "__main__":
    main()
