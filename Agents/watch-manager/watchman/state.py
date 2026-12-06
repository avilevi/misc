"""Durable state.

This is the memory the user asked for: which watch was last seen, through
which route, what is installed, and what is waiting to be installed because
the watch was not reachable at the time.

It lives under ~/.local/state, not in the repo, because it carries the learned
addresses and ports. Ports rotate constantly; treating one as configuration is
how a stale value gets reused.
"""
from __future__ import annotations

import json
import os
import tempfile
from pathlib import Path

from . import util
from .config import state_dir

SCHEMA = 1


def default_state() -> dict:
    return {
        "schema": SCHEMA,
        "created": util.now_iso(),
        "last_scan": None,
        "watches": {},
        "pending": {},
        "notes": [],
    }


def path() -> Path:
    return state_dir() / "state.json"


def load() -> dict:
    p = path()
    try:
        with open(p, "r", encoding="utf-8") as f:
            data = json.load(f)
    except FileNotFoundError:
        return default_state()
    except json.JSONDecodeError:
        # A corrupted state file must not make every session fail. Bank it and
        # start over; the next scan rebuilds the installed map.
        try:
            p.rename(p.with_suffix(".json.corrupt"))
        except OSError:
            pass
        data = default_state()
    data.setdefault("schema", SCHEMA)
    data.setdefault("watches", {})
    data.setdefault("pending", {})
    data.setdefault("notes", [])
    return data


def save(data: dict) -> Path:
    d = state_dir()
    d.mkdir(parents=True, exist_ok=True)
    data["schema"] = SCHEMA
    data["updated"] = util.now_iso()
    fd, tmp = tempfile.mkstemp(prefix="state.", suffix=".json", dir=d)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2, sort_keys=True)
            f.write("\n")
        os.chmod(tmp, 0o600)
        os.replace(tmp, d / "state.json")
    finally:
        try:
            os.unlink(tmp)
        except FileNotFoundError:
            pass
    return d / "state.json"


def watch_state(data: dict, watch_id: str, *, create: bool = True) -> dict:
    watches = data.setdefault("watches", {})
    if watch_id not in watches and create:
        watches[watch_id] = {
            "id": watch_id,
            "last_seen": None,
            "last_route": None,
            "addresses": [],
            "apps": {},
        }
    return watches.get(watch_id, {})


def ensure_watch(data: dict, watch_id: str, label: str = "", model: str = "") -> dict:
    ws = watch_state(data, watch_id)
    ws.setdefault("id", watch_id)
    ws.setdefault("apps", {})
    ws.setdefault("addresses", [])
    if label:
        ws["label"] = label
    if model:
        ws["model"] = model
    return ws


def record_seen(data: dict, watch_id: str, *, route: str, serial: str,
                address: str | None, props: dict) -> dict:
    ws = ensure_watch(data, watch_id, model=props.get("model", ""))
    ws.setdefault("first_seen", util.now_iso())
    ws["last_seen"] = util.now_iso()
    ws["last_route"] = route
    ws["last_serial"] = serial
    if props:
        ws["props"] = props
    if address:
        remember_address(data, watch_id, address, route)
    return ws


def remember_address(data: dict, watch_id: str, address: str, via: str) -> None:
    if not address or ":" not in address:
        return
    ws = ensure_watch(data, watch_id)
    addresses = ws.setdefault("addresses", [])
    for entry in addresses:
        if entry.get("address") == address:
            entry["seen"] = util.now_iso()
            entry["via"] = via
            entry["ok"] = True
            break
    else:
        addresses.append({
            "address": address,
            "via": via,
            "seen": util.now_iso(),
            "ok": True,
        })
    # Keep the learned list short: an address not seen for ages is not a route.
    addresses.sort(key=lambda e: e.get("seen") or "", reverse=True)
    del addresses[20:]


def record_networks(data: dict, watch_id: str, networks: list[dict]) -> None:
    ws = ensure_watch(data, watch_id)
    ws["networks"] = networks
    ws["networks_seen"] = util.now_iso()


def set_app(data: dict, watch_id: str, package: str, info: dict) -> None:
    ws = ensure_watch(data, watch_id)
    ws.setdefault("apps", {})[package] = info


def get_app(data: dict, watch_id: str, package: str) -> dict | None:
    ws = data.get("watches", {}).get(watch_id, {})
    return (ws.get("apps") or {}).get(package)


def known_apps(data: dict, watch_id: str) -> dict:
    ws = data.get("watches", {}).get(watch_id, {})
    return dict(ws.get("apps") or {})


def set_pending(data: dict, watch_id: str, package: str, record: dict | None) -> None:
    bucket = data.setdefault("pending", {}).setdefault(watch_id, {})
    if record is None:
        bucket.pop(package, None)
        if not bucket:
            data["pending"].pop(watch_id, None)
    else:
        old = bucket.get(package) or {}
        if old.get("since"):
            record.setdefault("since", old["since"])
        else:
            record.setdefault("since", util.now_iso())
        bucket[package] = record


def pending_for(data: dict, watch_id: str | None = None) -> list[dict]:
    out = []
    buckets = data.get("pending", {})
    ids = [watch_id] if watch_id else list(buckets)
    for wid in ids:
        for pkg, rec in (buckets.get(wid) or {}).items():
            item = dict(rec)
            item["watch"] = wid
            item["package"] = pkg
            out.append(item)
    out.sort(key=lambda r: r.get("since") or "")
    return out


def set_project_flag(data: dict, watch_id: str, project_id: str, key: str, value) -> None:
    ws = ensure_watch(data, watch_id)
    ws.setdefault("projects", {}).setdefault(project_id, {})[key] = value


def get_project_flags(data: dict, watch_id: str) -> dict:
    ws = data.get("watches", {}).get(watch_id, {})
    return dict(ws.get("projects") or {})


def add_note(data: dict, text: str) -> None:
    notes = data.setdefault("notes", [])
    notes.append({"at": util.now_iso(), "text": text})
    del notes[:-50]


def mark_scan(data: dict) -> None:
    data["last_scan"] = util.now_iso()
