#!/usr/bin/env python3
"""Set up ~/.msmtprc so this machine can send mail as either NovaLife address.

Two accounts are defined below:

  novalife  sends as info@novalife.co.il. The mailbox owning the app password is
            marina@novalife.co.il — in Google Workspace the password belongs to
            the mailbox, and info@ is an alias it is allowed to send as. So this
            account needs no new credential: pass --import with the unified-inbox
            .env and it picks the password up from there.

  avi       sends as avi.levi99@gmail.com. Needs its own app password (Google
            Account -> Security -> App passwords, which requires 2-Step
            Verification).

Passwords are never printed. Any password already in ~/.msmtprc is preserved, so
re-running only asks for what is missing.

Usage:
    python3 setup_msmtp.py --import ~/git/NovaLife/novalife-unified-inbox/backend/.env
    python3 setup_msmtp.py --only avi              # prompts for that account
    python3 setup_msmtp.py --test-to you@example.com
"""

import argparse
import getpass
import os
import re
import subprocess
import sys
from pathlib import Path

ACCOUNTS = [
    {
        "key": "novalife",
        "login": "marina@novalife.co.il",
        "from": "info@novalife.co.il",
        "name": "NovaLife",
        "default": True,
    },
    {
        "key": "avi",
        "login": "avi.levi99@gmail.com",
        "from": "avi.levi99@gmail.com",
        "name": "Avi Levi",
        "default": False,
    },
]

CONFIG = Path.home() / ".msmtprc"
LOG = Path.home() / ".msmtp.log"
CA_BUNDLE = "/etc/ssl/certs/ca-certificates.crt"
PORT = 465  # implicit TLS; this is what the existing working config uses

HEADER = """\
# Written by misc/draft-emails/setup_msmtp.py — contains credentials.
# Keep this file at mode 600; msmtp refuses to run if it is world-readable.
#
#   novalife -> sends as info@novalife.co.il  (default)
#   avi      -> sends as avi.levi99@gmail.com
#
# Send with:  msmtp --account=avi --read-envelope-from <to>
# or via    :  draft-emails/send_email.py --via smtp --account avi ...

defaults
tls on
tls_starttls off
tls_trust_file {ca}
logfile {log}
host smtp.gmail.com
port {port}
auth on

"""


def read_existing_passwords():
    """Pull any passwords already in ~/.msmtprc, keyed by account name."""
    found = {}
    if not CONFIG.exists():
        return found
    current = None
    for line in CONFIG.read_text(errors="replace").splitlines():
        line = line.strip()
        m = re.match(r"account\s+([\w.-]+)\s*$", line)
        if m:
            current = m.group(1)
            continue
        m = re.match(r"password\s+(.+)$", line)
        if m and current:
            found[current] = m.group(1).strip()
    return found


def import_env(path):
    """Return (smtp_user, smtp_pass) from a .env file, or (None, None)."""
    p = Path(path).expanduser()
    if not p.exists():
        sys.exit(f"No such file: {p}")
    vals = {}
    for line in p.read_text(errors="replace").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        vals[k.strip()] = v.strip().strip('"').strip("'")
    return vals.get("SMTP_USER"), vals.get("SMTP_PASS")


def normalise(pw):
    """Google shows app passwords as four groups of four; strip the spaces."""
    pw = re.sub(r"\s+", "", pw or "")
    if pw and len(pw) != 16:
        print(f"  warning: {len(pw)} characters, not 16 — continuing anyway",
              file=sys.stderr)
    return pw


def collect_passwords(only, imported, use_stdin):
    existing = read_existing_passwords()
    passwords = {}

    for acct in ACCOUNTS:
        key = acct["key"]
        if only and key not in only:
            if key in existing:
                passwords[key] = existing[key]
            continue

        # an imported .env wins only for the account whose login it names
        if imported and imported[0] == acct["login"] and imported[1]:
            passwords[key] = normalise(imported[1])
            print(f"[{key}] took password from the imported .env "
                  f"({imported[0]})")
            continue

        if key in existing:
            passwords[key] = existing[key]
            print(f"[{key}] reusing the password already in {CONFIG}")
            continue

        if use_stdin:
            pw = normalise(sys.stdin.readline())
        else:
            print(f"\n[{key}] app password for {acct['login']}")
            print(f"      (this account sends as {acct['from']})")
            try:
                pw = normalise(getpass.getpass("      password: "))
            except EOFError:
                pw = ""
        if not pw:
            print(f"[{key}] skipped — no password given; it will be left out")
            continue
        passwords[key] = pw

    return passwords


def write_config(passwords):
    blocks = []
    for acct in ACCOUNTS:
        pw = passwords.get(acct["key"])
        if not pw:
            blocks.append(f"# account {acct['key']} omitted — no password set\n")
            continue
        # NB: msmtp has no from_name. The display name comes from the message's
        # own From: header, which send_email.py builds via --from-name.
        blocks.append(
            f"account {acct['key']}\n"
            f"user {acct['login']}\n"
            f"password {pw}\n"
            f"from {acct['from']}\n"
        )

    default = next((a["key"] for a in ACCOUNTS
                    if a["default"] and a["key"] in passwords), None)
    if not default:
        default = next((a["key"] for a in ACCOUNTS if a["key"] in passwords), None)
    if not default:
        sys.exit("No accounts had a password, so there is nothing to write.")

    body = HEADER.format(ca=CA_BUNDLE, log=LOG, port=PORT) + "\n".join(blocks)
    body += f"\naccount default : {default}\n"

    if CONFIG.exists():
        backup = CONFIG.with_name(".msmtprc.bak")
        backup.write_bytes(CONFIG.read_bytes())
        os.chmod(backup, 0o600)
        print(f"\nBacked up the previous config to {backup}")

    CONFIG.touch(mode=0o600, exist_ok=True)
    os.chmod(CONFIG, 0o600)
    CONFIG.write_text(body)
    os.chmod(CONFIG, 0o600)

    mode = CONFIG.stat().st_mode & 0o777
    print(f"Wrote {CONFIG} (mode {mode:o}, default account: {default})")
    if mode & 0o077:
        sys.exit("Refusing to continue: the config is readable by others.")


def verify(key):
    """msmtp --serverinfo connects and authenticates without sending."""
    result = subprocess.run(["msmtp", f"--account={key}", "--serverinfo"],
                            text=True, capture_output=True)
    if result.returncode != 0:
        print(f"  [{key}] AUTH FAILED: "
              f"{(result.stderr or result.stdout).strip()[:200]}", file=sys.stderr)
        return False
    print(f"  [{key}] authentication OK")
    return True


def send_test(key, to):
    acct = next(a for a in ACCOUNTS if a["key"] == key)
    msg = (f"From: {acct['name']} <{acct['from']}>\n"
           f"To: {to}\n"
           f"Subject: msmtp test ({key})\n"
           f"MIME-Version: 1.0\n"
           f"Content-Type: text/plain; charset=utf-8\n"
           f"\n"
           f"If you are reading this, sending as {acct['from']} works.\n")
    result = subprocess.run(["msmtp", f"--account={key}", to],
                            input=msg, text=True, capture_output=True)
    if result.returncode != 0:
        print(f"  [{key}] test send failed: {result.stderr.strip()}", file=sys.stderr)
        return False
    print(f"  [{key}] test email sent to {to}")
    return True


def main():
    p = argparse.ArgumentParser(description=__doc__,
                                formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--import", dest="import_file", metavar="ENVFILE",
                   help="reuse SMTP_USER/SMTP_PASS from an existing .env")
    p.add_argument("--only", action="append", metavar="KEY",
                   help="limit to one account; repeatable")
    p.add_argument("--password-stdin", action="store_true",
                   help="read the password from stdin instead of prompting")
    p.add_argument("--test-to", metavar="ADDRESS",
                   help="send a test mail from each account")
    args = p.parse_args()

    imported = import_env(args.import_file) if args.import_file else None
    if imported and not imported[0]:
        print(f"warning: {args.import_file} has no SMTP_USER", file=sys.stderr)

    passwords = collect_passwords(args.only, imported, args.password_stdin)
    if not passwords:
        sys.exit("No passwords collected — nothing to do.")
    write_config(passwords)

    print("\nVerifying:")
    ok = {k: verify(k) for k in passwords}
    if args.test_to:
        print("\nTest sends:")
        for k in passwords:
            if ok[k]:
                send_test(k, args.test_to)
    sys.exit(0 if all(ok.values()) else 1)


if __name__ == "__main__":
    main()
