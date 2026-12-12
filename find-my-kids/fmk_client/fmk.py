#!/usr/bin/env python3
"""Find My Kids — own-account API client.

Talks to api.findmykids.org exactly as the app does: GET with query params and
the RPC-style ?method=<namespace>.<method>. Authenticated calls carry u=<access
token>. Uses only what the account itself is entitled to; no gate is bypassed.
"""
import argparse
import json
import os
import random
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime

BASE = "https://api.findmykids.org"
UA = "okhttp/4.12.0"
# FMK_STATE keeps separate accounts apart, e.g. the family's second-parent account.
STATE_PATH = os.environ.get("FMK_STATE") or os.path.expanduser(
    "~/.local/state/find-my-kids/state.json")
STATE_DIR = os.path.dirname(STATE_PATH)
UID_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"  # the app's own deviceUid alphabet


class ApiError(Exception):
    pass


def load_state():
    try:
        with open(STATE_PATH) as f:
            st = json.load(f)
    except FileNotFoundError:
        return {}
    if "accessToken" in st and "legacyToken" not in st:  # older layout
        st["legacyToken"] = st.pop("accessToken")
    return st


def save_state(st):
    os.makedirs(STATE_DIR, mode=0o700, exist_ok=True)
    tmp = STATE_PATH + ".tmp"
    with open(tmp, "w") as f:
        json.dump(st, f, indent=2)
    os.chmod(tmp, 0o600)
    os.replace(tmp, STATE_PATH)


def device_uid(st):
    if not st.get("deviceUid"):
        rng = random.SystemRandom()
        st["deviceUid"] = "".join(rng.choice(UID_ALPHABET) for _ in range(10))
        save_state(st)
    return st["deviceUid"]


def post_json(path, body):
    req = urllib.request.Request(BASE + path, data=json.dumps(body).encode(),
                                 method="POST", headers={"User-Agent": UA,
                                 "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.loads(r.read())
    except urllib.error.HTTPError as e:
        raise ApiError(f"HTTP {e.code}: {e.read()[:300]!r}")


def ensure_access(st):
    """Trade the legacy token for an OAuth access token (1 h), cached in state."""
    o = st.get("oauth") or {}
    if o.get("access_token") and float(o.get("expires_at") or 0) > time.time() + 60:
        return o["access_token"]
    legacy = st.get("legacyToken")
    if not legacy:
        raise ApiError("not logged in — run: fmk.py login --email <your email>")
    d = post_json("/auth/v1/session/exchange-legacy",
                  {"legacy_token": legacy, "platform": "android",
                   "device_id": device_uid(st), "app_version": "2013281"})
    r = d.get("result") or {}
    if not r.get("access_token"):
        raise ApiError(f"token exchange failed: {json.dumps(d)[:300]}")
    st["oauth"] = {"access_token": r["access_token"],
                   "refresh_token": r.get("refresh_token"),
                   "expires_at": time.time() + int(r.get("expires_in") or 0)}
    save_state(st)
    return st["oauth"]["access_token"]


def call(path, params=None, token=None, method=None, _retry=True):
    """One API call. Returns the envelope; raises ApiError on error!=0 or HTTP failure."""
    params = {k: v for k, v in (params or {}).items() if v is not None}
    params["method"] = method or path.strip("/").replace("/", ".")
    if token:
        params["u"] = token
    url = BASE + path + "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            raw = r.read()
    except urllib.error.HTTPError as e:
        if e.code == 401 and _retry and token:
            st = load_state()
            st.pop("oauth", None)  # force a fresh exchange
            return call(path, params, ensure_access(st), method, _retry=False)
        if e.code == 401:
            raise ApiError("401 Unauthorized — run login again")
        raise ApiError(f"HTTP {e.code}: {e.read()[:300]!r}")
    try:
        obj = json.loads(raw)
    except ValueError:
        raise ApiError(f"non-JSON response: {raw[:300]!r}")
    if str(obj.get("error")) not in ("0",):
        raise ApiError(f"API error {obj.get('error')}: {obj.get('errorText')!r}")
    return obj


def extract_token(result):
    """Mirror the app's z2 token extraction: OAuth object first, then plain string."""
    cands = []
    if isinstance(result, dict):
        cands.append(("result", result))
        for k in ("token", "newToken", "new_token"):
            v = result.get(k)
            if isinstance(v, dict):
                cands.append((k, v))
    for name, c in cands:
        if "access_token" in c or "refresh_token" in c:
            return {"access_token": c.get("access_token"),
                    "refresh_token": c.get("refresh_token"),
                    "expires_in": c.get("expires_in"),
                    "source": name}
    if isinstance(result, str):
        return {"access_token": result, "source": "result-string"}
    if isinstance(result, dict):
        for k in ("u", "token", "newToken", "new_token"):  # wh2.h order
            v = result.get(k)
            if isinstance(v, str) and v:
                return {"access_token": v, "source": k}
    return {}


def need_token(st):
    return ensure_access(st)


def circle_children(token):
    """Children of the account's family circles.

    A second parent's account has no rows in `getChildren`; the children it may
    watch are members of its family circle (`/v2/user/circles`). A child
    member's `user_id` is the same childId the geo APIs take, and the response's
    `users` array carries the name and device type."""
    res = call("/v2/user/circles", token=token).get("result") or {}
    profiles = {str(u.get("user_id")): u for u in res.get("users") or []}
    children = {}
    for circle in res.get("circles_info") or []:
        for member in circle.get("members") or []:
            if member.get("role") != "Child":
                continue
            status = member.get("status")
            if status and status != "Active":
                continue
            cid = str(member.get("user_id") or "")
            if not cid:
                continue
            profile = profiles.get(cid) or {}
            settings = profile.get("settings") or {}
            children[cid] = {
                "childId": cid,
                "name": settings.get("name") or "",
                "deviceType": profile.get("device_type") or "",
            }
    return children


def fetch_children(token):
    """The account's children: its own (getChildren) plus its circles' children.

    `getChildren` is empty for a second-parent account, so both sources are
    merged, keyed by the real childId the geo APIs use."""
    result = call("/user/getChildren", token=token).get("result") or {}
    children = {}
    for relation_id, child in result.items():
        real = str(child.get("childId") or relation_id)
        children[real] = dict(child, childId=real)
    try:
        extra = circle_children(token)
    except ApiError:
        if not children:  # circles is the only source for a second-parent account
            raise
        extra = {}  # enrichment failed; the account's own children still stand
    for cid, child in extra.items():
        children.setdefault(cid, child)
    return children


def pick_child(children, want):
    """Match by name / relation key / childId; return the DTO's real childId.

    The map key of getChildren is a relation id; the geo APIs want the DTO's
    own childId field, which differs."""
    def real(cid, c):
        return str(c.get("childId") or cid), c

    if not want and len(children) == 1:
        return real(*next(iter(children.items())))
    for cid, c in children.items():
        if want in (cid, c.get("childId"), c.get("name")):
            return real(cid, c)
    for cid, c in children.items():
        if want and want.lower() in str(c.get("name", "")).lower():
            return real(cid, c)
    raise ApiError(f"child {want!r} not found; available: "
                   + ", ".join(f"{c.get('name')} ({c.get('childId') or cid})"
                               for cid, c in children.items()))


def cmd_send_code(args, st):
    uid = device_uid(st)
    obj = call("/user/sendAuthCodeByEmail", {"email": args.email, "deviceUid": uid})
    print("code sent:", json.dumps(obj.get("result")))


def cmd_login(args, st):
    code = args.code or input("code from email: ").strip()
    uid = device_uid(st)
    obj = call("/user/authByEmailAndCodeV2",
               {"email": args.email, "code": code, "deviceUid": uid})
    tok = extract_token(obj.get("result"))
    if not tok.get("access_token"):
        os.makedirs(STATE_DIR, mode=0o700, exist_ok=True)
        dump = os.path.join(STATE_DIR, "last_login.json")
        with open(dump, "w") as f:
            json.dump(obj, f, indent=2)
        os.chmod(dump, 0o600)
        res = obj.get("result")
        print(f"no token in login answer; full answer saved to {dump}")
        if isinstance(res, dict):
            print("result keys:", ", ".join(res.keys()))
        return 2
    st.update({
        "email": args.email,
        "legacyToken": tok.get("access_token"),
        "tokenSource": tok.get("source"),
        "tokenObtainedAt": datetime.now().isoformat(timespec="seconds"),
    })
    st.pop("oauth", None)
    save_state(st)
    ensure_access(st)  # prove the exchange works now
    print(f"logged in; legacy + OAuth tokens stored in {STATE_PATH}")


def cmd_children(args, st):
    tok = need_token(st)
    children = fetch_children(tok)
    if not children:
        print("no children on this account")
        return
    for cid, c in children.items():
        print(f"{c.get('name')}\t{cid}\ttype={c.get('deviceType')} "
              f"status={c.get('status')} phone={c.get('devicePhoneNumber')}")


def cmd_where(args, st):
    tok = need_token(st)
    children = fetch_children(tok)
    cid, ch = pick_child(children, args.child)
    if not args.all:
        # last fix + battery + warnings, one call
        obj = call("/user/getChildCoordAndWarnings", {"childId": cid}, token=tok)
        res = obj.get("result") or {}
        geo = res.get("lastGeoData") or {}
        print(f"{ch.get('name')}\t{geo.get('latitude')},{geo.get('longitude')}"
              f"\tacc={geo.get('accuracy')}m battery={geo.get('batteryLevel')}"
              f"\tts={geo.get('setCoordsTime')}\twarnings={res.get('warnings')}")
        return
    from_date = args.from_date or datetime.now().strftime("%Y-%m-%d 00:00:00")
    obj = call("/geo/getChildCoordsHistory2",
               {"child": cid, "fromDate": from_date}, token=tok)
    result = obj.get("result") or {}
    recs = result.get("records") if isinstance(result, dict) else None
    if recs is None and isinstance(result, dict):
        recs = [r for k, r in result.items() if isinstance(r, dict)]  # "0","1",… map
    recs = recs or []
    if not recs:
        print("no records; raw answer:")
        print(json.dumps(result, indent=2)[:800])
        return
    recs.sort(key=lambda r: str(r.get("ts") or ""))
    for r in recs:
        print(f"{ch.get('name')}\t{r.get('latitude')},{r.get('longitude')}"
              f"\tacc={r.get('accuracy')}m speed={r.get('speed')} ts={r.get('ts')}"
              f"\tsource={r.get('source')}")


def cmd_minutes(args, st):
    tok = need_token(st)
    obj = call("/user/getLiveMinutes", token=tok)
    print(json.dumps(obj.get("result"), indent=2))


def cmd_raw(args, st):
    params = {}
    for kv in args.param or []:
        k, _, v = kv.partition("=")
        params[k] = v
    tok = None if args.no_auth else need_token(st)
    obj = call(args.path, params, token=tok)
    print(json.dumps(obj, indent=2)[:4000])


def main(argv=None):
    p = argparse.ArgumentParser(description="Find My Kids own-account client")
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("send-code", help="email a login code")
    s.add_argument("--email", required=True)
    s.set_defaults(fn=cmd_send_code)

    s = sub.add_parser("login", help="exchange a code for tokens")
    s.add_argument("--email", required=True)
    s.add_argument("--code")
    s.set_defaults(fn=cmd_login)

    s = sub.add_parser("children", help="list the account's children")
    s.set_defaults(fn=cmd_children)

    s = sub.add_parser("where", help="last known position")
    s.add_argument("--child", help="child name or id (default: the only child)")
    s.add_argument("--from", dest="from_date", help='history start, e.g. "2026-12-11 00:00:00"')
    s.add_argument("--all", action="store_true", help="print every record")
    s.set_defaults(fn=cmd_where)

    s = sub.add_parser("minutes", help="Sound Around minutes balance")
    s.set_defaults(fn=cmd_minutes)

    s = sub.add_parser("raw", help="raw GET against the API")
    s.add_argument("path", help="e.g. /user/getChildren")
    s.add_argument("--param", action="append", help="k=v (repeatable)")
    s.add_argument("--no-auth", action="store_true")
    s.set_defaults(fn=cmd_raw)

    args = p.parse_args(argv)
    st = load_state()
    try:
        return args.fn(args, st) or 0
    except ApiError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
