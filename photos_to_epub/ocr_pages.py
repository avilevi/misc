#!/usr/bin/env python3
"""OCR page images through Google Drive (Docs conversion) and cache the text.

Reads the order file written by the caller -- one line per image:
    <index>\t<timestamp>\t<absolute path>

Outputs <outdir>/<index>.txt. Already-cached pages are skipped, so the run can
be resumed. The temporary Google Docs are deleted after export.
"""

from __future__ import annotations

import argparse
import configparser
import json
import sys
import time
from pathlib import Path

from google.auth.transport.requests import Request
from google.oauth2.credentials import Credentials
from googleapiclient.discovery import build
from googleapiclient.errors import HttpError
from googleapiclient.http import MediaFileUpload

RCLONE_CONF = Path.home() / ".config" / "rclone" / "rclone.conf"
REMOTE = "Google-Drive"


def service():
    cfg = configparser.ConfigParser()
    cfg.read(RCLONE_CONF)
    s = dict(cfg[REMOTE])
    tok = json.loads(s["token"])
    creds = Credentials(
        token=tok.get("access_token"),
        refresh_token=tok.get("refresh_token"),
        token_uri="https://oauth2.googleapis.com/token",
        client_id=s["client_id"],
        client_secret=s["client_secret"],
        scopes=["https://www.googleapis.com/auth/drive"],
    )
    if not creds.valid:
        creds.refresh(Request())
    return build("drive", "v3", credentials=creds)


def ocr(svc, path: Path, name: str) -> str:
    mime = "image/png" if path.suffix.lower() == ".png" else "image/jpeg"
    media = MediaFileUpload(str(path), mimetype=mime, resumable=False)
    doc = svc.files().create(
        body={"name": name, "mimeType": "application/vnd.google-apps.document"},
        media_body=media,
        fields="id",
    ).execute()
    try:
        data = svc.files().export(fileId=doc["id"], mimeType="text/plain").execute()
        return data.decode("utf-8")
    finally:
        try:
            svc.files().delete(fileId=doc["id"]).execute()
        except HttpError:
            pass


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("order_file", type=Path)
    ap.add_argument("outdir", type=Path)
    ap.add_argument("--start", type=int, default=1, help="first index (inclusive)")
    ap.add_argument("--end", type=int, default=10**9, help="last index (inclusive)")
    args = ap.parse_args()
    args.outdir.mkdir(parents=True, exist_ok=True)

    rows = []
    for line in args.order_file.read_text(encoding="utf-8").splitlines():
        idx, _ts, path = line.split("\t", 2)
        idx = int(idx)
        if args.start <= idx <= args.end:
            rows.append((idx, Path(path)))

    svc = service()
    done = skipped = failed = 0
    for idx, path in rows:
        out = args.outdir / f"{idx:04d}.txt"
        if out.exists() and out.stat().st_size > 0:
            skipped += 1
            continue
        for attempt in range(4):
            try:
                text = ocr(svc, path, f"ocr-tmol-{idx:04d}")
                out.write_text(text, encoding="utf-8")
                done += 1
                break
            except (HttpError, OSError) as exc:
                wait = 2 ** attempt
                print(f"{idx:04d} retry in {wait}s: {exc}", file=sys.stderr)
                time.sleep(wait)
        else:
            failed += 1
            print(f"{idx:04d} FAILED", file=sys.stderr)
        if done and done % 25 == 0:
            print(f"... {done} done", file=sys.stderr)
    print(f"done={done} skipped={skipped} failed={failed}", file=sys.stderr)


if __name__ == "__main__":
    main()
