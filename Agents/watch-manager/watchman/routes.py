"""Finding the watch.

The routes, in the order they are tried:

1. an address the caller gave (`--address`), through the phone and then locally
2. a watch already attached to this machine's adb
3. a watch already attached to the phone's adb (over Termux ssh)
4. mDNS on the phone — this is how the rotating wireless-debugging port is
   discovered without a person reading it off a screen
5. addresses that worked before, with their ports, through the phone
6. mDNS here, and the same learned addresses locally

The watch is on the carrier network almost all the time (`10.25.x`), which this
machine cannot route to; the phone is, so the phone route comes first for any
learned or discovered address. The local route is still tried because when the
watch is on the house Wi-Fi it can work, and it costs one `adb devices` call to
rule out.

A port read off a screen is often dead within minutes. Nothing here trusts a
stored port over mDNS, and every attempt records why it failed so the agent can
tell the person the next physical step instead of "unreachable".
"""
from __future__ import annotations

from dataclasses import dataclass, field

from . import adb, state as state_mod, util
from .config import Config, PhoneConfig, WatchConfig
from .transport import Transport, phone_ssh_hint, phone_ssh_probe


@dataclass
class Attempt:
    via: str
    target: str
    ok: bool
    detail: str = ""


@dataclass
class Route:
    transport: Transport
    serial: str
    via: str
    address: str | None
    props: dict


@dataclass
class Discovery:
    route: Route | None
    attempts: list[Attempt] = field(default_factory=list)
    phone_ok: bool = False
    phone_error: str = ""
    notes: list[str] = field(default_factory=list)

    @property
    def hint(self) -> str:
        return self.notes[-1] if self.notes else ""


def _connect_and_probe(target: str, via: str, phone: PhoneConfig | None,
                       watch: WatchConfig, attempts: list[Attempt]) -> Route | None:
    r = adb.adb_connect(target, phone=phone if via == "phone-ssh" else None)
    text = (r.stdout + " " + r.stderr).strip()
    lowered = text.lower()
    if "failed" in lowered or "cannot connect" in lowered or "unable to connect" in lowered:
        attempts.append(Attempt(via, target, False, util.short(text, 120)))
        return None
    return _probe(target, via, phone, watch, attempts, connected_text=text)


def _probe(target: str, via: str, phone: PhoneConfig | None, watch: WatchConfig,
           attempts: list[Attempt], connected_text: str = "") -> Route | None:
    transport = adb.make_transport(target, phone=phone if via == "phone-ssh" else None)
    props = adb.identify(transport)
    if not adb.is_watch(props):
        detail = props.get("error") or (
            f"answered as {props.get('model') or 'unknown'}"
            f" ({props.get('characteristics') or 'no characteristics'})"
        )
        attempts.append(Attempt(via, target, False, util.short(detail, 120)))
        return None
    if watch.model and not _model_matches(watch, props):
        attempts.append(Attempt(
            via, target, False,
            f"a watch, but {props.get('model')} is not {watch.model}",
        ))
        return None
    attempts.append(Attempt(via, target, True, connected_text or "connected"))
    return Route(transport=transport, serial=target, via=via,
                 address=target if ":" in target else None, props=props)


def _model_matches(watch: WatchConfig, props: dict) -> bool:
    wanted = (watch.model or "").lower()
    model = (props.get("model") or "").lower()
    if not wanted or not model:
        return True
    return wanted in model or model in wanted


def _connected_serials(phone: PhoneConfig | None) -> list[str]:
    return [d["serial"] for d in adb.adb_devices(phone=phone) if d["state"] == "device"]


def _learned_targets(data: dict, watch_id: str) -> list[dict]:
    ws = data.get("watches", {}).get(watch_id, {})
    out = []
    for entry in ws.get("addresses", []):
        address = entry.get("address") or ""
        if entry.get("ok") and ":" in address:
            out.append(entry)
    out.sort(key=lambda e: e.get("seen") or "", reverse=True)
    return out


def discover(config: Config, watch: WatchConfig, data: dict, *,
             address: str | None = None, log=None) -> Discovery:
    phone = config.phone
    d = Discovery(route=None)
    tried: set[tuple[str, str]] = set()

    def note(msg: str) -> None:
        if msg and msg not in d.notes:
            d.notes.append(msg)
        if log:
            log(msg)

    def attempt(target: str, via: str, *, connect: bool = True) -> Route | None:
        key = (via, target)
        if key in tried:
            return None
        tried.add(key)
        route = (
            _connect_and_probe(target, via, phone, watch, d.attempts)
            if connect else
            _probe(target, via, phone, watch, d.attempts)
        )
        return route

    phone_checked = False

    def ensure_phone() -> bool:
        """Probe the phone only when a phone route is actually about to be used.

        A watch already attached to this machine's adb should not wait ten
        seconds for a refused ssh to a phone it does not need.
        """
        nonlocal phone_checked
        if phone_checked:
            return d.phone_ok
        phone_checked = True
        probe = phone_ssh_probe(phone)
        d.phone_ok = probe.ok
        if not probe.ok:
            d.phone_error = phone_ssh_hint(probe, phone)
            note(f"phone route unavailable: {d.phone_error}")
        return d.phone_ok

    # 1. An explicit address wins. A bare IP with no port goes through mDNS.
    if address:
        if ":" in address:
            for via in ("phone-ssh", "local"):
                if via == "phone-ssh" and not ensure_phone():
                    continue
                route = attempt(address, via)
                if route:
                    return _finish(d, route, data, watch)
        else:
            # Try to find the port for that IP in mDNS; a bare IP cannot be
            # connected to, and pretending otherwise hides the real step.
            targets = []
            if ensure_phone():
                targets += adb.adb_mdns(phone=phone)
            targets += adb.adb_mdns()
            matches = [t for t in targets if t.startswith(address + ":")]
            if not matches:
                note(f"{address} given without a port, and mDNS did not advertise it — "
                     "on the watch open Wireless debugging and give the ip:port from that screen")
            for target in matches:
                for via in ("phone-ssh", "local"):
                    if via == "phone-ssh" and not d.phone_ok:
                        continue
                    route = attempt(target, via)
                    if route:
                        return _finish(d, route, data, watch)

    # 2. Already connected here.
    for serial in _connected_serials(None):
        route = attempt(serial, "local", connect=False)
        if route:
            return _finish(d, route, data, watch)

    # 3. Already connected on the phone.
    if ensure_phone():
        for serial in _connected_serials(phone):
            route = attempt(serial, "phone-ssh", connect=False)
            if route:
                return _finish(d, route, data, watch)

        # 4. mDNS on the phone: the only way to get a rotating port with no
        #    person reading it.
        for target in adb.adb_mdns(phone=phone):
            route = attempt(target, "phone-ssh")
            if route:
                return _finish(d, route, data, watch)

        # 5. Addresses that worked before, newest first.
        for entry in _learned_targets(data, watch.id):
            route = attempt(entry["address"], "phone-ssh")
            if route:
                return _finish(d, route, data, watch)

    # 6. mDNS here, then the learned addresses locally.
    for target in adb.adb_mdns():
        route = attempt(target, "local")
        if route:
            return _finish(d, route, data, watch)

    for entry in _learned_targets(data, watch.id):
        route = attempt(entry["address"], "local")
        if route:
            return _finish(d, route, data, watch)

    # 7. The configured home-Wi-Fi leases. A bare IP is not a route; record it
    #    as knowledge for the person, not as another blind attempt.
    for entry in watch.known_addresses:
        addr = entry.get("address") or ""
        if addr and ":" not in addr:
            note(f"{watch.label} has been seen at {addr} ({entry.get('note', 'home Wi-Fi')}); "
                 "its wireless-debugging port is not in that address")

    _explain_failure(d, watch)
    return d


def _finish(d: Discovery, route: Route, data: dict, watch: WatchConfig) -> Discovery:
    d.route = route
    state_mod.record_seen(
        data, watch.id,
        route=route.via,
        serial=route.serial,
        address=route.address,
        props=route.props,
    )
    return d


def _explain_failure(d: Discovery, watch: WatchConfig) -> None:
    if not d.phone_ok:
        d.notes.append(
            f"{watch.label} was not reachable here, and the phone route is down. "
            "The watch is usually on the carrier network, so the phone is the way in: "
            "open Termux on the phone and run `sshd`, then retry."
        )
    else:
        d.notes.append(
            f"the phone route works but {watch.label} did not answer. On the watch: "
            "Developer options → ADB debugging → Wireless debugging, leave that screen "
            "open (its Wi-Fi sleeps otherwise), and keep the watch on the charger while "
            "working. The port rotates; mDNS should find it, or pass --address ip:port."
        )


def pair(target: str, code: str, *, phone_ok: bool, phone: PhoneConfig) -> tuple[bool, str]:
    """Pair with the watch. Tried via the phone first; that is the route that works."""
    errors = []
    for via, p in (("phone-ssh", phone), ("local", None)):
        if via == "phone-ssh" and not phone_ok:
            continue
        r = adb.adb_pair(target, code, phone=p)
        text = (r.stdout + " " + r.stderr).strip()
        if r.ok and "failed" not in text.lower() and "error" not in text.lower():
            return True, f"paired via {via}: {util.short(text, 120)}"
        errors.append(f"{via}: {util.short(text, 140) or f'exit {r.returncode}'}")
    return False, "; ".join(errors) or "no route to pair"


def phone_route_ok(phone: PhoneConfig) -> tuple[bool, str]:
    r = phone_ssh_probe(phone)
    return r.ok, "" if r.ok else phone_ssh_hint(r, phone)
