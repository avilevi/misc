#!/usr/bin/env python3
"""Send an HTML email as a multipart/alternative message.

Two transports:

  gmail  Gmail API over OAuth (token cached in token.json). Least-privilege
         scope gmail.send. First run opens a browser for consent.
  smtp   msmtp, which reads its own account config from ~/.msmtprc.

Usage:
    ./send_email.py --html course_welcome.html --to someone@example.com
    ./send_email.py --html course_welcome.html --to x@y.z --via smtp
    ./send_email.py --html course_welcome.html --dry-run   # write .eml, send nothing
"""

import argparse
import html as html_mod
import json
import os
import pickle
import re
import subprocess
import sys

# the loopback redirect is plain http; oauthlib refuses that by default.
os.environ.setdefault("OAUTHLIB_INSECURE_TRANSPORT", "1")

from email.mime.image import MIMEImage
from email.mime.multipart import MIMEMultipart
from email.mime.text import MIMEText
from email.utils import formataddr, formatdate, make_msgid
from pathlib import Path

SCRIPT_DIR = Path(__file__).parent
DEFAULT_SUBJECT = "ברוכים הבאים לתכנית ההכשרה השנתית של NovaLife"
DEFAULT_SENDER_NAME = "NovaLife"

# gmail.send is all this tool needs: it cannot read or delete mail.
SCOPES = ["https://www.googleapis.com/auth/gmail.send"]
DEFAULT_CREDENTIALS = SCRIPT_DIR / "client_secret.json"
DEFAULT_TOKEN = SCRIPT_DIR / "token.pickle"
AUTH_STATE = SCRIPT_DIR / ".oauth_state.json"  # PKCE verifier, between the two auth steps


# ── auth ───────────────────────────────────────────────────────────────────

REDIRECT_PORT = 8765
REDIRECT_URI = f"http://localhost:{REDIRECT_PORT}/"


def _catch_redirect(port, timeout):
    """Listen once on `port` for the OAuth redirect. Returns the code, or None.

    This is what makes the flow work over SSH: if the browser is on this
    machine it lands here on its own, and if it is not, the caller falls back
    to asking for the code by hand.
    """
    import threading
    from http.server import BaseHTTPRequestHandler, HTTPServer
    from urllib.parse import parse_qs, urlparse

    box = {}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            qs = parse_qs(urlparse(self.path).query)
            box["code"] = (qs.get("code") or [None])[0]
            box["error"] = (qs.get("error") or [None])[0]
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            self.wfile.write("<h2>Authorized — you can close this tab.</h2>".encode())

        def log_message(self, *args):
            pass

    try:
        server = HTTPServer(("127.0.0.1", port), Handler)
    except OSError as exc:
        print(f"(port {port} unavailable: {exc} — falling back to manual code entry)",
              file=sys.stderr)
        return None

    server.timeout = timeout
    server.handle_request()  # blocks for one request, or until the timeout
    server.server_close()
    if box.get("error"):
        sys.exit(f"Authorization denied: {box['error']}")
    return box.get("code")


def _auth_cli(print_url, code):
    """Two-step auth for shells with no browser and no TTY.

        ./send_email.py --auth-url              # prints the URL
        ./send_email.py --auth-code '<pasted>'  # finishes, caches the token
    """
    from google_auth_oauthlib.flow import InstalledAppFlow

    if not DEFAULT_CREDENTIALS.exists():
        sys.exit(f"Missing {DEFAULT_CREDENTIALS}")

    if print_url:
        flow = InstalledAppFlow.from_client_secrets_file(str(DEFAULT_CREDENTIALS), SCOPES)
        flow.redirect_uri = REDIRECT_URI
        url, _ = flow.authorization_url(prompt="consent", access_type="offline")
        # PKCE: the second step must reuse this, so stash it (owner-only).
        fd = os.open(AUTH_STATE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump({"code_verifier": flow.code_verifier}, f)
        print(url)
        return

    verifier = None
    if AUTH_STATE.exists():
        verifier = json.loads(AUTH_STATE.read_text()).get("code_verifier")

    flow = InstalledAppFlow.from_client_secrets_file(
        str(DEFAULT_CREDENTIALS), SCOPES, code_verifier=verifier)
    flow.redirect_uri = REDIRECT_URI
    flow.fetch_token(code=_extract_code(code))

    with open(DEFAULT_TOKEN, "wb") as f:
        pickle.dump(flow.credentials, f)
    AUTH_STATE.unlink(missing_ok=True)
    print(f"Authorized. Token cached at {DEFAULT_TOKEN}")


def _extract_code(raw):
    """Accept either a bare code or the whole localhost URL we landed on."""
    raw = raw.strip()
    if "code=" in raw:
        from urllib.parse import parse_qs, urlparse
        return (parse_qs(urlparse(raw).query).get("code") or [""])[0]
    return raw


def get_credentials(credentials_path=DEFAULT_CREDENTIALS, token_path=DEFAULT_TOKEN,
                    timeout=180):
    """Cached OAuth credentials, running the consent flow when needed."""
    from google.auth.transport.requests import Request
    from google_auth_oauthlib.flow import InstalledAppFlow

    creds = None
    if Path(token_path).exists():
        with open(token_path, "rb") as f:
            creds = pickle.load(f)

    if creds and not creds.valid and creds.expired and creds.refresh_token:
        try:
            creds.refresh(Request())
        except Exception as exc:
            print(f"Token refresh failed ({exc}); re-authenticating.", file=sys.stderr)
            creds = None

    if not creds or not creds.valid:
        if not Path(credentials_path).exists():
            sys.exit(
                f"Missing {credentials_path}\n"
                "Download an OAuth client (Desktop app) from Google Cloud Console\n"
                "and save it there. See the repo CLAUDE.md for the full pattern."
            )
        flow = InstalledAppFlow.from_client_secrets_file(str(credentials_path), SCOPES)
        flow.redirect_uri = REDIRECT_URI
        auth_url, _ = flow.authorization_url(prompt="consent", access_type="offline")

        print("\nOpen this URL in a browser and approve access:\n")
        print(auth_url)
        print(f"\nWaiting up to {timeout}s for the redirect to localhost:{REDIRECT_PORT} ...")

        code = _catch_redirect(REDIRECT_PORT, timeout)
        if not code:
            print("Didn't catch it. Your browser will land on a page that fails to load — "
                  "that is expected.\nCopy the whole address bar URL and paste it below.")
            try:
                code = _extract_code(input("Code or URL: "))
            except EOFError:
                sys.exit("No code entered.")
        if not code:
            sys.exit("No authorization code received.")

        flow.fetch_token(code=code)
        creds = flow.credentials
        with open(token_path, "wb") as f:
            pickle.dump(creds, f)
        print(f"Authorized. Token cached at {token_path}")
        print("(If this expires again in ~7 days, publish the OAuth app in Google Cloud "
              "Console → APIs & Services → OAuth consent screen.)")

    return creds


# ── message construction ───────────────────────────────────────────────────

def html_to_text(html):
    """A plain-text sibling for the HTML part. Crude, but it keeps the
    message multipart/alternative, which matters for deliverability."""
    s = re.sub(r"(?is)<(script|style|head)\b.*?</\1>", "", html)
    s = re.sub(r"(?s)<!--.*?-->", "", s)
    # the hidden inbox-preview block is display:none; it has no place in the text part
    s = re.sub(r"(?is)<div\b[^>]*display\s*:\s*none[^>]*>.*?</div>", "", s)
    s = re.sub(r"(?i)<br\s*/?>", "\n", s)
    s = re.sub(r"(?i)</(p|div|tr|h[1-6]|table)>", "\n\n", s)
    s = re.sub(r"(?i)</t[dh]>", "  ", s)
    # if the link text is already the URL, don't print the URL twice
    s = re.sub(r"(?i)<a\b[^>]*href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>",
               lambda m: m.group(2) if m.group(2).strip() in m.group(1) else f"{m.group(2)} ({m.group(1)})",
               s, flags=re.S)
    s = re.sub(r"(?s)<[^>]+>", "", s)
    s = html_mod.unescape(s)
    s = re.sub(r"[ \t ]+", " ", s)
    s = re.sub(r"\n\s*\n\s*\n+", "\n\n", s)
    return "\n".join(line.strip() for line in s.splitlines()).strip() + "\n"


def _image_part(path, cid):
    """An inline image referenced from the HTML as src="cid:<cid>"."""
    data = path.read_bytes()
    subtype = {"png": "png", "jpg": "jpeg", "jpeg": "jpeg",
               "gif": "gif", "webp": "webp"}.get(path.suffix.lstrip(".").lower())
    if not subtype:
        sys.exit(f"Unsupported image type: {path}")
    part = MIMEImage(data, _subtype=subtype)
    part.add_header("Content-ID", f"<{cid}>")
    # filename keeps Outlook from treating it as an unknown attachment
    part.add_header("Content-Disposition", "inline", filename=path.name)
    return part


def build_message(html, sender, to, subject, sender_name=DEFAULT_SENDER_NAME,
                  plain_text=None, assets_dir=None, cc=None):
    msg = MIMEMultipart("alternative")
    msg["From"] = formataddr((sender_name, sender)) if sender_name else sender
    msg["To"] = to
    if cc:
        msg["Cc"] = ", ".join(cc)
    msg["Subject"] = subject
    msg["Date"] = formatdate(localtime=True)
    msg["Message-ID"] = make_msgid(domain=sender.split("@")[-1] if "@" in sender else None)

    html_part = MIMEText(html, "html", "utf-8")

    # Anything the HTML points at with cid: gets attached inline, so the logo
    # renders even when the recipient blocks remote images.
    cids = sorted(set(re.findall(r'src=["\']cid:([^"\']+)["\']', html)))
    if cids:
        assets_dir = Path(assets_dir) if assets_dir else SCRIPT_DIR / "assets"
        related = MIMEMultipart("related")
        related.attach(html_part)
        for cid in cids:
            matches = list(assets_dir.glob(f"{cid}.*"))
            if not matches:
                sys.exit(f"HTML references cid:{cid} but nothing matching "
                         f"{assets_dir}/{cid}.* exists")
            related.attach(_image_part(matches[0], cid))
        html_part = related

    # plain part first: clients render the LAST part they understand.
    msg.attach(MIMEText(plain_text if plain_text is not None else html_to_text(html),
                        "plain", "utf-8"))
    msg.attach(html_part)
    return msg


# ── transports ─────────────────────────────────────────────────────────────

def send_via_gmail(msg, credentials_path=DEFAULT_CREDENTIALS, token_path=DEFAULT_TOKEN):
    import base64

    from googleapiclient.discovery import build

    creds = get_credentials(credentials_path, token_path)
    service = build("gmail", "v1", credentials=creds)
    raw = base64.urlsafe_b64encode(msg.as_bytes()).decode()
    sent = service.users().messages().send(userId="me", body={"raw": raw}).execute()
    return f"Gmail API id={sent['id']}"


def msmtp_account_from(account=None):
    """The From address ~/.msmtprc has for this account (or the default one).

    Lets `--via smtp` pick the right sender without repeating it on the command
    line, so --account avi and --account novalife send as different people.
    """
    config = Path.home() / ".msmtprc"
    if not config.exists():
        return None
    blocks, current, default = {}, None, None
    for line in config.read_text(errors="replace").splitlines():
        line = line.strip()
        if line.startswith("account default"):
            default = line.split(":", 1)[-1].strip()
            continue
        m = re.match(r"account\s+([\w.-]+)\s*$", line)
        if m:
            current = m.group(1)
            blocks[current] = {}
            continue
        m = re.match(r"from\s+(\S+@\S+)", line)
        if m and current:
            blocks[current]["from"] = m.group(1)
    key = account or default
    return blocks.get(key, {}).get("from")


def send_via_smtp(msg, to, account=None):
    """Hand the message to msmtp, which owns the account config."""
    cmd = ["msmtp"] + ([f"--account={account}"] if account else []) + \
          ["--read-envelope-from", to]
    try:
        result = subprocess.run(cmd, input=msg.as_string(),
                                text=True, capture_output=True)
    except FileNotFoundError:
        sys.exit("msmtp not found. Install it, or use --via gmail.")
    if result.returncode != 0:
        sys.exit(f"msmtp failed: {result.stderr.strip()}")
    return f"msmtp ({account})" if account else "msmtp"


# ── cli ────────────────────────────────────────────────────────────────────

def main():
    p = argparse.ArgumentParser(description="Send an HTML email.")
    p.add_argument("--html", default=str(SCRIPT_DIR / "course_welcome.html"),
                   help="HTML file to send")
    p.add_argument("--to", required=False, help="recipient address")
    p.add_argument("--from", dest="sender", default=None,
                   help="sender address. With --via smtp it defaults to the "
                        "account's own from address; with --via gmail to "
                        "avi.levi99@gmail.com")
    p.add_argument("--from-name", default=DEFAULT_SENDER_NAME,
                   help="display name on the From header (default: %(default)s)")
    p.add_argument("--subject", default=DEFAULT_SUBJECT)
    p.add_argument("--reply-to", default=None)
    p.add_argument("--cc", action="append", default=[], metavar="ADDRESS",
                   help="Cc a recipient; repeat for several")
    p.add_argument("--via", choices=["gmail", "smtp"], default="gmail")
    p.add_argument("--account", default=None,
                   help="msmtp account to send through, e.g. novalife or avi. "
                        "Defaults to the account marked default in ~/.msmtprc "
                        "(novalife, i.e. info@novalife.co.il).")
    p.add_argument("--dry-run", action="store_true",
                   help="write the .eml next to the HTML and send nothing")
    p.add_argument("--text", default=None,
                   help="plain-text part from this file instead of auto-converting")
    p.add_argument("--auth-url", action="store_true",
                   help="print the consent URL and exit (no terminal needed)")
    p.add_argument("--auth-code", metavar="CODE", default=None,
                   help="exchange a pasted authorization code, then exit")
    args = p.parse_args()

    if args.auth_url or args.auth_code:
        _auth_cli(args.auth_url, args.auth_code)
        return

    html_path = Path(args.html)
    if not html_path.exists():
        sys.exit(f"No such file: {html_path}")
    html = html_path.read_text(encoding="utf-8")

    if args.sender:
        sender = args.sender
    elif args.via == "smtp":
        sender = msmtp_account_from(args.account) or "avi.levi99@gmail.com"
    else:
        sender = "avi.levi99@gmail.com"
    args.sender = sender

    if not args.to and not args.dry_run:
        sys.exit("--to is required (or use --dry-run)")

    plain = Path(args.text).read_text(encoding="utf-8") if args.text else None
    msg = build_message(html, args.sender, args.to or "dry-run@example.invalid",
                        args.subject, args.from_name, plain, cc=args.cc)
    if args.reply_to:
        msg["Reply-To"] = args.reply_to

    if args.dry_run:
        out = html_path.with_suffix(".eml")
        out.write_bytes(msg.as_bytes())
        print(f"Dry run — wrote {out} ({out.stat().st_size} bytes, nothing sent)")
        print(f"  From:    {msg['From']}")
        print(f"  To:      {msg['To']}")
        print(f"  Subject: {msg['Subject']}")
        print(f"  Parts:   {[part.get_content_type() for part in msg.walk() if part != msg]}")
        return

    sent_via = (send_via_gmail(msg) if args.via == "gmail"
                else send_via_smtp(msg, args.to, args.account))
    print(f"Sent to {args.to} via {sent_via}")
    print(f"  Subject: {msg['Subject']}")


if __name__ == "__main__":
    main()
