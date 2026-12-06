"""adb queries and the parsers for their output.

The parsers are pure functions so they can be tested without a watch. The
device-facing wrappers are deliberately tolerant: a watch that has gone to
sleep mid-query should produce a missing field, not an exception that loses
the whole scan.
"""
from __future__ import annotations

import re

from . import androidtools, util
from .config import PhoneConfig
from .transport import PhoneTransport, Transport


# ── adb devices / mDNS ──────────────────────────────────────────────────────

def parse_devices(text: str) -> list[dict]:
    rows = []
    for line in (text or "").splitlines():
        line = line.strip()
        if not line or line.startswith("List of devices"):
            continue
        if line.startswith("* daemon") or line.startswith("adb server"):
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[1] in {"device", "offline", "unauthorized", "recovery", "sideload", "connecting"}:
            rows.append({"serial": parts[0], "state": parts[1]})
    return rows


def parse_mdns(text: str) -> list[str]:
    """Targets from `adb mdns services`, as ip:port.

    Lines look like:
        adb-2A3B4C._adb-tls-connect._tcp.    192.168.31.236:41235
        adb-2A3B4C._adb-tls-pairing._tcp.    192.168.31.236:37411
    Only connect targets are useful for an unattended run; pairing is a person
    reading a code off the watch, so those are excluded here and handled by the
    explicit `pair` command.
    """
    targets = []
    for line in (text or "").splitlines():
        if "_adb-tls-connect._tcp" not in line:
            continue
        m = re.search(r"(\d{1,3}(?:\.\d{1,3}){3}):(\d{2,5})", line)
        if m:
            targets.append(f"{m.group(1)}:{m.group(2)}")
    # Stable order, no duplicates.
    seen = set()
    out = []
    for t in targets:
        if t not in seen:
            seen.add(t)
            out.append(t)
    return out


# ── device identity ─────────────────────────────────────────────────────────

PROPS = [
    "ro.product.model",
    "ro.build.characteristics",
    "ro.build.version.release",
    "ro.build.version.sdk",
    "ro.serialno",
    "ro.product.name",
]


def parse_props(text: str) -> dict:
    props = {}
    for line in (text or "").splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            props[k.strip()] = v.strip()
    return props


def identify(transport: Transport) -> dict:
    command = "; ".join(
        f'printf "%s=" "{p}"; getprop "{p}"' for p in PROPS
    )
    r = transport.shell(command, timeout=20)
    props = parse_props(r.stdout)
    return {
        "model": props.get("ro.product.model", ""),
        "characteristics": props.get("ro.build.characteristics", ""),
        "release": props.get("ro.build.version.release", ""),
        "sdk": _int(props.get("ro.build.version.sdk")),
        "serialno": props.get("ro.serialno", ""),
        "product": props.get("ro.product.name", ""),
        "raw": props,
        "error": r.stderr.strip() if not r.ok else "",
    }


def is_watch(props: dict) -> bool:
    return "watch" in (props.get("characteristics") or "").lower()


# ── package state ───────────────────────────────────────────────────────────

_VERSION_CODE_RE = re.compile(r"\bversionCode=(\d+)")
_VERSION_NAME_RE = re.compile(r"\bversionName=(\S+)")
_LAST_UPDATE_RE = re.compile(r"\blastUpdateTime=([0-9]{4}-[0-9]{2}-[0-9]{2} [0-9:]*)")
_FIRST_INSTALL_RE = re.compile(r"\bfirstInstallTime=([0-9]{4}-[0-9]{2}-[0-9]{2} [0-9:]*)")
_PACKAGE_RE = re.compile(r"Package \[([^\]]+)\]")


def parse_package_info(text: str, package: str) -> dict | None:
    if not text:
        return None
    if f"Unable to find package" in text and f"Package [{package}]" not in text:
        return None
    if f"Package [{package}]" not in text:
        return None
    code = _VERSION_CODE_RE.search(text)
    name = _VERSION_NAME_RE.search(text)
    last = _LAST_UPDATE_RE.search(text)
    first = _FIRST_INSTALL_RE.search(text)
    return {
        "versionCode": int(code.group(1)) if code else None,
        "versionName": name.group(1) if name else "",
        "lastUpdateTime": last.group(1) if last else None,
        "firstInstallTime": first.group(1) if first else None,
    }


def package_info(transport: Transport, package: str) -> dict | None:
    """A package record, None if it is genuinely absent, or {"error": ...}.

    The difference matters: a dumpsys that failed because the connection died
    must not be recorded as "not installed". That would silently wipe the
    installed map on a flaky wireless-debugging link.
    """
    r = transport.shell(f"dumpsys package {package}", timeout=30)
    if not r.ok:
        return {"error": util.short(r.stderr or r.stdout or f"exit {r.returncode}", 160)}
    return parse_package_info(r.stdout, package)


def parse_package_list(text: str) -> list[str]:
    out = []
    for line in (text or "").splitlines():
        line = line.strip()
        if line.startswith("package:"):
            pkg = line.split(":", 1)[1].split()[0]
            if pkg:
                out.append(pkg)
    return sorted(set(out))


def installed_packages(transport: Transport) -> list[str]:
    r = transport.shell("pm list packages -3", timeout=30)
    return parse_package_list(r.stdout)


# ── device health ───────────────────────────────────────────────────────────

def parse_battery(text: str) -> dict:
    level = re.search(r"\blevel:\s*(\d+)", text or "")
    status = re.search(r"\bstatus:\s*(\d+)", text or "")
    ac = re.search(r"\bAC powered:\s*(true|false)", text or "", re.I)
    usb = re.search(r"\bUSB powered:\s*(true|false)", text or "", re.I)
    wireless = re.search(r"\bWireless powered:\s*(true|false)", text or "", re.I)
    powered = any(m and m.group(1).lower() == "true" for m in (ac, usb, wireless))
    status_num = int(status.group(1)) if status else None
    return {
        "level": int(level.group(1)) if level else None,
        "status": status_num,
        "charging": powered or status_num in (2, 5),
        "full": status_num == 5,
    }


def battery(transport: Transport) -> dict:
    r = transport.shell("dumpsys battery", timeout=15)
    return parse_battery(r.stdout) if r.ok else {}


def parse_ip_addresses(text: str) -> list[dict]:
    out = []
    for line in (text or "").splitlines():
        m = re.search(r"^\s*\d+:\s+(\S+)\s+inet\s+(\d+(?:\.\d+){3})/(\d+)", line)
        if m:
            iface, ip, prefix = m.group(1), m.group(2), m.group(3)
            if iface != "lo":
                out.append({"iface": iface, "ip": ip, "prefix": int(prefix)})
    return out


def ip_addresses(transport: Transport) -> list[dict]:
    r = transport.shell("ip -4 -o addr show", timeout=15)
    return parse_ip_addresses(r.stdout) if r.ok else []


def parse_screen_timeout(text: str) -> int | None:
    try:
        return int((text or "").strip().splitlines()[0])
    except (ValueError, IndexError):
        return None


def screen_timeout(transport: Transport) -> int | None:
    r = transport.shell("settings get system screen_off_timeout", timeout=15)
    return parse_screen_timeout(r.stdout) if r.ok else None


def parse_free_space(text: str) -> int | None:
    """Available kilobytes from `df -k /data`."""
    lines = [l for l in (text or "").splitlines() if l.strip()]
    if len(lines) < 2:
        return None
    parts = lines[-1].split()
    # Filesystem 1K-blocks Used Available Use% Mounted
    try:
        return int(parts[3])
    except (IndexError, ValueError):
        return None


def free_space(transport: Transport) -> int | None:
    r = transport.shell("df -k /data", timeout=15)
    return parse_free_space(r.stdout) if r.ok else None


def set_screen_timeout(transport: Transport, millis: int) -> util.Result:
    return transport.shell(f"settings put system screen_off_timeout {int(millis)}", timeout=15)


# ── display rotation ────────────────────────────────────────────────────────
#
# A watch should be locked at rotation 0. The Galaxy Watch Ultra uses a
# landscape lock while it is docked and can leave it behind after coming off
# the charger: the face and the UI sit 90° sideways. It is a persisted setting,
# not a live charging state — the battery and dock services report off-charger
# and the lock survives a reboot, so only `wm user-rotation lock 0` clears it.

def parse_rotation(text: str) -> dict:
    """`wm user-rotation` output: `free` or `lock N` (one line)."""
    raw = next((line.strip() for line in (text or "").splitlines() if line.strip()), "")
    m = re.match(r"lock\s+([0-3])$", raw, re.I)
    if m:
        n = int(m.group(1))
        return {"raw": raw, "mode": "lock", "locked": True,
                "rotation": n, "normal": n == 0}
    if raw.lower() == "free":
        return {"raw": raw, "mode": "free", "locked": False,
                "rotation": None, "normal": False}
    return {"raw": raw, "mode": "unknown", "locked": None,
            "rotation": None, "normal": False}


def rotation_state(transport: Transport) -> dict:
    """The display rotation and the two Settings.System values behind it.

    `wm user-rotation` is the convenient view; the settings are the state that
    persists, so both are read and the settings are the fallback when `wm` is
    missing or fails.
    """
    r = transport.shell(
        "echo WM=$(wm user-rotation); "
        "echo USER=$(settings get system user_rotation); "
        "echo ACCEL=$(settings get system accelerometer_rotation)",
        timeout=15,
    )
    fields = {}
    for line in (r.stdout or "").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            fields[key.strip()] = value.strip()
    wm = fields.get("WM", "")
    user = _int(fields.get("USER"))
    accel = _int(fields.get("ACCEL"))
    state = parse_rotation(wm)
    if state["mode"] == "unknown" and user is not None:
        state = {
            "raw": wm,
            "mode": "lock" if accel == 0 else "free",
            "locked": accel == 0,
            "rotation": user,
            "normal": accel == 0 and user == 0,
        }
    state.update({
        "user_rotation": user,
        "accelerometer_rotation": accel,
        "error": "" if r.ok else util.short(r.stderr or r.stdout, 160),
    })
    return state


def set_rotation(transport: Transport, rotation: int = 0) -> util.Result:
    """Lock the display to a rotation. 0 is the watch's normal pose.

    `wm user-rotation lock` also turns the accelerometer off, so the display
    stays where it is put instead of following gravity.
    """
    rotation = int(rotation)
    if rotation not in (0, 1, 2, 3):
        raise ValueError("rotation must be 0..3")
    return transport.shell(f"wm user-rotation lock {rotation}", timeout=15)


# ── adb endpoints ───────────────────────────────────────────────────────────

def local_adb(args: list[str], timeout: float = 20) -> util.Result:
    return util.run([androidtools.adb_path()] + args, timeout=timeout)


def phone_adb(phone: PhoneConfig, args: list[str], timeout: float = 20) -> util.Result:
    import shlex
    from .transport import ssh_options
    remote = shlex.join([phone.adb] + args)
    return util.run(
        ["ssh"] + ssh_options(phone)
        + [f"{phone.ssh_user}@{phone.tailscale_ip}", remote],
        timeout=timeout,
    )


def adb_connect(target: str, *, phone: PhoneConfig | None = None, timeout: float = 12) -> util.Result:
    args = ["connect", target]
    return phone_adb(phone, args, timeout=timeout) if phone else local_adb(args, timeout=timeout)


def adb_pair(target: str, code: str, *, phone: PhoneConfig | None = None, timeout: float = 30) -> util.Result:
    args = ["pair", target, code]
    return phone_adb(phone, args, timeout=timeout) if phone else local_adb(args, timeout=timeout)


def adb_devices(*, phone: PhoneConfig | None = None, timeout: float = 20) -> list[dict]:
    args = ["devices"]
    r = phone_adb(phone, args, timeout=timeout) if phone else local_adb(args, timeout=timeout)
    return parse_devices(r.stdout)


def adb_mdns(*, phone: PhoneConfig | None = None, timeout: float = 20) -> list[str]:
    args = ["mdns", "services"]
    r = phone_adb(phone, args, timeout=timeout) if phone else local_adb(args, timeout=timeout)
    return parse_mdns(r.stdout)


def make_transport(serial: str, *, phone: PhoneConfig | None = None) -> Transport:
    return PhoneTransport(phone, serial) if phone else _local(serial)


def _local(serial: str) -> Transport:
    from .transport import LocalTransport
    return LocalTransport(serial)


def _int(value):
    try:
        return int(value)
    except (TypeError, ValueError):
        return None
