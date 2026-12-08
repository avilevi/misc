"""watchctl — the watch manager's hands.

The agent talks to the watch only through this CLI. That is not ceremony: the
route resolution, the pending queue, the installed-version identity and the
post-install verification all live here so that every session gets the same
answer, and so that a session that "just runs adb" cannot quietly leave the
state lying.
"""
from __future__ import annotations

import argparse
import json
import os
import shlex
import sys
import time
from pathlib import Path

from . import adb, androidtools, projectreg, routes, scan, state as state_mod, util
from .config import Config, WatchConfig, load_config, state_dir

EXIT_OK = 0
EXIT_FAIL = 1
EXIT_USAGE = 2
EXIT_UNCONFIRMED = 3
EXIT_UNREACHABLE = 4


# ── formatting ──────────────────────────────────────────────────────────────

def _installed_text(status: "scan.ProjectStatus") -> str:
    if not status.baseline_known:
        return "unknown"
    installed = status.installed
    if not installed:
        return "not installed"
    code = installed.get("versionCode")
    name = installed.get("versionName") or "?"
    return f"{name} ({code if code is not None else '?'})"


def _artifact_text(status: "scan.ProjectStatus") -> str:
    info = status.artifact.info
    if not info:
        return "no artifact"
    code = info.versionCode
    return f"{info.versionName or '?'} ({code if code is not None else '?'})"


def _verdict(status: "scan.ProjectStatus") -> tuple[str, str]:
    """(tag, explanation) for one project on one watch."""
    d = status.decision
    if d.get("pending") is True:
        return "PENDING", d.get("detail", "")
    if status.artifact.info is None and status.build.get("needs"):
        # Nothing is built, so there is nothing to compare. Say what to do.
        return "BUILD", status.build.get("reason", "")
    if d.get("pending") is None:
        return "UNKNOWN", d.get("detail", "")
    if status.build.get("needs"):
        return "BUILD", status.build.get("reason", "")
    return "current", d.get("detail", "")


def _battery_text(device: dict) -> str:
    b = device.get("battery") or {}
    if not b.get("level"):
        return "battery unknown"
    s = f"{b['level']}%"
    if b.get("full"):
        s += ", full"
    elif b.get("charging"):
        s += ", charging"
    return s


def _rotation_text(state: dict) -> str:
    raw = state.get("raw") or "unknown"
    detail = (f"settings user={state.get('user_rotation')} "
              f"accel={state.get('accelerometer_rotation')}")
    if state.get("normal"):
        verdict = "normal"
    elif state.get("mode") == "free":
        verdict = "auto-rotating, not locked at 0"
    else:
        verdict = "STUCK sideways"
    return f"{raw} — {verdict} ({detail})"


def _device_line(result: "scan.ScanResult") -> str:
    d = result.device
    model = d.get("model") or result.watch.model
    release = d.get("release") or ""
    sdk = d.get("sdk")
    head = result.watch.label or model
    if model and model != head:
        head += f" — {model}"
    if release:
        head += f" · Wear OS {release}" + (f" / SDK {sdk}" if sdk else "")
    return head


def _status_report(result: "scan.ScanResult", data: dict) -> str:
    w = result.watch
    out = []
    out.append(_device_line(result))
    route = result.route
    if route:
        out.append(f"  route     {route.transport.describe()}")
    else:
        last = (data.get("watches", {}).get(w.id, {}) or {}).get("last_seen")
        out.append(f"  route     unreachable — last seen {util.human_age(last)}")
    if result.device:
        b = _battery_text(result.device)
        timeout = result.device.get("screen_off_timeout")
        free = result.device.get("free_kb")
        extra = []
        if timeout is not None:
            extra.append(f"screen {timeout / 1000:.0f}s")
        if free:
            extra.append(f"free {free / 1024 / 1024:.1f} GB")
        out.append("  device    " + " · ".join([b] + extra))
        nets = result.device.get("networks") or []
        if nets:
            out.append("  network   " + ", ".join(f"{n['ip']} ({n['iface']})" for n in nets))
    if result.statuses:
        out.append("  apps")
        for s in result.statuses:
            tag, detail = _verdict(s)
            out.append(
                f"    {s.project.id:<18} {_installed_text(s):<18} -> {_artifact_text(s):<18} {tag}"
                + (f" — {util.short(detail, 80)}" if detail and tag != "current" else "")
            )
    pend = result.pending()
    if pend:
        out.append("  pending   " + ", ".join(s.project.id for s in pend))
    for warn in result.warnings:
        out.append(f"  warning   {warn}")
    return "\n".join(out)


# ── connection helper ───────────────────────────────────────────────────────

def _connect(config: Config, watch: WatchConfig, data: dict, *,
             address: str | None = None, log=None) -> routes.Discovery:
    return routes.discover(config, watch, data, address=address, log=log)


def _print_attempts(discovery: routes.Discovery) -> None:
    failures = [a for a in discovery.attempts if not a.ok]
    if failures:
        print("  tried:")
        for a in failures[-10:]:
            print(f"    {a.via:<10} {a.target:<30} {util.short(a.detail, 90)}")
    elif not discovery.attempts:
        print("  no adb targets were reachable")
    if discovery.notes:
        for note in discovery.notes[:-1]:
            print("  note: " + note)
        print("  next: " + discovery.notes[-1])


def _scan_or_queue(config: Config, watch: WatchConfig, data: dict,
                   address: str | None, *, quiet: bool = False) -> tuple[scan.ScanResult, routes.Discovery]:
    discovery = _connect(config, watch, data, address=address)
    if discovery.route:
        result = scan.scan_device(config, watch, data, discovery.route)
    else:
        result = scan.scan_offline(config, watch, data)
    result.hint = discovery.hint  # type: ignore[attr-defined]
    state_mod.save(data)
    return result, discovery


# ── commands ────────────────────────────────────────────────────────────────

def cmd_status(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    if not watch:
        print(f"unknown watch: {args.watch}", file=sys.stderr)
        return EXIT_USAGE
    if args.offline:
        result = scan.scan_offline(config, watch, data)
        discovery = routes.Discovery(route=None)
    else:
        result, discovery = _scan_or_queue(config, watch, data, args.address)
    if args.json:
        print(json.dumps(_status_json(config, result, data, discovery), indent=2, ensure_ascii=False))
        return EXIT_OK
    print(_status_report(result, data))
    if not result.route:
        _print_attempts(discovery)
    return EXIT_OK


def _status_json(config: Config, result: "scan.ScanResult", data: dict,
                 discovery: routes.Discovery) -> dict:
    w = result.watch
    return {
        "watch": {
            "id": w.id,
            "label": w.label,
            "model": w.model,
            "reachable": result.reachable,
            "last_seen": (data.get("watches", {}).get(w.id, {}) or {}).get("last_seen"),
            "route": result.route.transport.describe() if result.route else None,
            "device": result.device,
        },
        "projects": [
            {
                "id": s.project.id,
                "name": s.project.name,
                "package": s.project.package,
                "installed": s.installed,
                "artifact": s.artifact.to_json(),
                "pending": s.decision.get("pending"),
                "reason": s.decision.get("reason"),
                "detail": s.decision.get("detail"),
                "needs_build": s.build.get("needs"),
                "build_reason": s.build.get("reason"),
            }
            for s in result.statuses
        ],
        "pending": [
            {"project": s.project.id, "detail": s.decision.get("detail")}
            for s in result.pending()
        ],
        "unknown_packages": result.unknown_packages,
        "warnings": result.warnings,
        "attempts": [a.__dict__ for a in discovery.attempts],
        "hint": discovery.hint,
    }


def cmd_projects(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    statuses = scan.statuses_from_state(config, watch, data) if watch else []
    by_id = {s.project.id: s for s in statuses}
    if args.json:
        print(json.dumps([
            {
                "id": p.id,
                "name": p.name,
                "summary": p.summary,
                "description": p.description,
                "package": p.package,
                "activity": p.activity,
                "repo": str(p.root),
                "version_mode": p.version_mode,
                "artifact": (by_id.get(p.id).artifact.to_json() if by_id.get(p.id) else None),
                "build": (by_id.get(p.id).build if by_id.get(p.id) else None),
            }
            for p in config.projects
        ], indent=2, ensure_ascii=False))
        return EXIT_OK
    for p in config.projects:
        print(f"{p.name}  ({p.id}) — {p.package}")
        print(f"  {p.description}")
        s = by_id.get(p.id)
        if s:
            info = s.artifact.info
            art = (f"{info.versionName} ({info.versionCode}) · {util.human_time(util.local_iso_from_epoch(int(info.mtime)))}"
                   if info else "missing")
            print(f"  artifact  {art}")
            tag, detail = _verdict(s)
            print(f"  verdict   {tag}" + (f" — {detail}" if detail else ""))
        print()
    return EXIT_OK


def cmd_pending(args) -> int:
    config = load_config()
    data = state_mod.load()
    items = state_mod.pending_for(data, args.watch)
    if args.json:
        enriched = []
        for item in items:
            project = next((p for p in config.projects if p.package == item["package"]), None)
            if project:
                installed = state_mod.get_app(data, item["watch"], project.package)
                item = dict(item)
                item["changes"] = projectreg.changes(project, installed)
            enriched.append(item)
        print(json.dumps(enriched, indent=2, ensure_ascii=False))
        return EXIT_OK
    if not items:
        print("no pending watch installs")
        return EXIT_OK
    by_watch: dict[str, list[dict]] = {}
    for item in items:
        by_watch.setdefault(item["watch"], []).append(item)
    for watch_id, watch_items in by_watch.items():
        ws = data.get("watches", {}).get(watch_id, {})
        print(f"{ws.get('label') or watch_id}  (last seen {util.human_age(ws.get('last_seen'))})")
        for item in watch_items:
            project = next((p for p in config.projects if p.package == item["package"]), None)
            inst = item.get("installed") or {}
            des = item.get("desired") or {}
            print(f"  {project.id if project else item['package']}: "
                  f"{inst.get('versionName') or '?'} ({inst.get('versionCode') or '?'}) -> "
                  f"{des.get('versionName') or '?'} ({des.get('versionCode') or '?'})"
                  f"   since {util.human_age(item.get('since'))} — {item.get('reason')}")
            if project:
                ch = projectreg.changes(project, state_mod.get_app(data, watch_id, project.package))
                if ch["baseline"]:
                    print(f"    baseline: {ch['baseline']}")
                for line in ch["commits"][:6]:
                    print(f"    {line}")
                if ch.get("dirty_count"):
                    print(f"    uncommitted: {ch['dirty_count']} change(s) under "
                          f"{', '.join(project.watch_paths or ['.'])}")
                    for line in ch.get("dirty", [])[:4]:
                        print(f"      {line}")
                if ch.get("other_commits"):
                    print(f"    ({ch['other_commits']} other commit(s) elsewhere in the repo)")
        print()
    return EXIT_OK


def cmd_changes(args) -> int:
    config = load_config()
    data = state_mod.load()
    try:
        project = config.project(args.project)
    except KeyError:
        print(f"unknown project: {args.project}", file=sys.stderr)
        return EXIT_USAGE
    watch = config.watch(args.watch)
    installed = state_mod.get_app(data, watch.id, project.package) if watch else None
    ch = projectreg.changes(project, installed)
    if args.json:
        print(json.dumps(ch, indent=2, ensure_ascii=False))
        return EXIT_OK
    print(f"{project.name} — {ch['baseline']}")
    if ch.get("note"):
        print(f"  {ch['note']}")
    for line in ch["commits"]:
        print(f"  {line}")
    if ch.get("dirty_count"):
        print(f"  uncommitted ({ch['dirty_count']}):")
        for line in ch["dirty"]:
            print(f"    {line}")
    if ch.get("other_commits"):
        print(f"  ({ch['other_commits']} other commit(s) elsewhere in the repo)")
    return EXIT_OK


def cmd_connect(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    if not watch:
        print(f"unknown watch: {args.watch}", file=sys.stderr)
        return EXIT_USAGE
    if args.pair:
        target, code = args.pair
        phone_ok, hint = routes.phone_route_ok(config.phone)
        if not phone_ok:
            print(f"phone route unavailable: {hint}")
        ok, detail = routes.pair(target, code, phone_ok=phone_ok, phone=config.phone)
        print(("paired: " if ok else "pairing failed: ") + detail)
        if not ok:
            return EXIT_FAIL
    discovery = _connect(config, watch, data, address=args.address)
    state_mod.save(data)
    if not discovery.route:
        print(f"{watch.label} is not reachable")
        _print_attempts(discovery)
        return EXIT_UNREACHABLE
    r = discovery.route
    if args.json:
        print(json.dumps({
            "watch": watch.id,
            "route": r.via,
            "serial": r.serial,
            "address": r.address,
            "props": r.props,
        }, indent=2))
        return EXIT_OK
    print(f"{watch.label}: connected")
    print(f"  route   {r.transport.describe()}")
    print(f"  model   {r.props.get('model') or '?'}  ({r.props.get('characteristics') or '?'})")
    print(f"  serial  {r.props.get('serialno') or r.serial}")
    return EXIT_OK


def cmd_install(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    if not watch:
        print(f"unknown watch: {args.watch}", file=sys.stderr)
        return EXIT_USAGE

    # Refresh the device state first. Installing against a stale version map is
    # how a downgrade gets attempted.
    result, discovery = _scan_or_queue(config, watch, data, args.address)
    if not result.reachable:
        print(f"{watch.label} is not reachable — the install is queued, not lost.")
        _print_attempts(discovery)
        pend = [s.project.id for s in result.pending()]
        if pend:
            print("  pending: " + ", ".join(pend))
        return EXIT_UNREACHABLE

    wanted: list[scan.ProjectStatus]
    if args.all_pending:
        wanted = result.pending()
    else:
        wanted = []
        for key in args.projects:
            try:
                project = config.project(key)
            except KeyError:
                print(f"unknown project: {key}", file=sys.stderr)
                return EXIT_USAGE
            status = next((s for s in result.statuses if s.project.id == project.id), None)
            if status:
                wanted.append(status)
    if not wanted:
        print("nothing to install")
        return EXIT_OK

    print(f"{watch.label} via {result.route.transport.describe()}")
    battery = (result.device.get("battery") or {})
    if battery.get("level") and battery["level"] < 20 and not battery.get("charging"):
        print(f"  warning: the watch is at {battery['level']}% and not charging — "
              "its wireless debugging drops when it sleeps; charge it first")
    for status in wanted:
        tag, detail = _verdict(status)
        print(f"  {status.project.id:<18} {_installed_text(status)} -> {_artifact_text(status)}   {tag}"
              + (f" — {util.short(detail, 100)}" if detail else ""))

    if args.dry_run:
        return EXIT_OK
    if not args.yes:
        print("\nnot installing. Re-run with --yes after the person has confirmed.")
        return EXIT_UNCONFIRMED

    failures = 0
    for status in wanted:
        problem = _preflight(status)
        if problem:
            print(f"\n{status.project.id}: refusing — {problem}")
            failures += 1
            continue
        if not _install_one(status, result.route.transport, data, watch.id, args):
            failures += 1
        else:
            # Persist each success immediately: a later project failing, or the
            # connection dropping, must not lose the record of what landed.
            state_mod.save(data)

    # Rescan so the state and the pending queue reflect the device, not hope.
    final = scan.scan_device(config, watch, data, result.route)
    state_mod.save(data)
    _print_install_summary(final)
    return EXIT_OK if failures == 0 else EXIT_FAIL


def _preflight(status: "scan.ProjectStatus") -> str | None:
    project = status.project
    artifact = status.artifact
    if artifact.info is None:
        return (artifact.warnings or ["no artifact"])[0]
    if artifact.info.debuggable and not project.allow_debug:
        # The watches run release APKs only. A debug build is a compile
        # artifact, not something to put on a wrist — refuse it even when a
        # project (or a stale queue entry) points at one.
        return ("this is a debug (debuggable) APK — the watch runs release "
                "APKs only. Build/publish the release and install that.")
    if artifact.info.package and artifact.info.package != project.package:
        return (f"the APK contains {artifact.info.package}, not {project.package} — "
                "this is the wrong module or the wrong app")
    installed = status.installed or {}
    code = artifact.info.versionCode
    installed_code = installed.get("versionCode")
    if project.version_mode == "versioncode" and code is not None and installed_code is not None and code < installed_code:
        return (f"downgrade: artifact is {code}, the watch has {installed_code}. "
                "Android refuses downgrades; publish a higher build number.")
    if project.same_signing_as_phone:
        phone_info, _source, _warnings = projectreg.phone_artifact(project)
        if phone_info is not None:
            match = androidtools.certs_match(artifact.info, phone_info)
            if match is False:
                return ("the watch APK is signed with a different certificate than the phone APK. "
                        "The Wearable Data Layer drops every message silently in that case.")
    return None


def _install_one(status: "scan.ProjectStatus", transport, data: dict, watch_id: str,
                 args) -> bool:
    project = status.project
    artifact = status.artifact
    assert artifact.info is not None
    info = artifact.info
    pre_last = (status.installed or {}).get("lastUpdateTime")

    print(f"\n{project.id}: installing {Path(info.path).name} "
          f"({info.versionName or '?'} / {info.versionCode if info.versionCode is not None else '?'})")
    if project.same_signing_as_phone:
        phone_info, psource, pwarnings = projectreg.phone_artifact(project)
        if phone_info is None:
            print("  note: no phone APK to compare signing against")
        else:
            match = androidtools.certs_match(info, phone_info)
            if match is None:
                print("  note: could not compare signing certificates (no apksigner or no certs)")
            if psource == "local" and pwarnings:
                print("  note: " + pwarnings[0])

    r = transport.install(Path(info.path))
    text = (r.stdout + "\n" + r.stderr).strip()
    success = r.ok and "Success" in text and "Failure" not in text
    if not success and "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in text:
        if not _uninstall_first(status, transport, args):
            return False
        r = transport.install(Path(info.path))
        text = (r.stdout + "\n" + r.stderr).strip()
        success = r.ok and "Success" in text and "Failure" not in text
        if success:
            # The state the app held is gone; make sure the person knows the
            # install is not the same as the app being configured.
            print(f"  installed after uninstall — {project.uninstall_risk}")
    if not success:
        print("  install failed:")
        for line in text.splitlines()[-6:]:
            print(f"    {line}")
        if "INSTALL_FAILED_INSUFFICIENT_STORAGE" in text:
            print(f"    free space on the watch: {adb.free_space(transport)} KB")
        return False
    print("  install reported Success")

    post = adb.package_info(transport, project.package)
    if post is None:
        print("  verification failed: the package is not visible after the install")
        return False
    if post.get("error"):
        print(f"  verification failed: the watch did not answer ({post['error']})")
        return False
    if pre_last and post.get("lastUpdateTime") == pre_last:
        # adb printed Success, but the device did not move. That is the exact
        # failure the "one Success covered two devices" habit produced; the
        # install is not to be recorded.
        print(f"  verification failed: lastUpdateTime is unchanged ({pre_last})")
        return False
    rec = scan.record_install(data, watch_id, status, post)
    print(f"  verified: {post.get('versionName')} ({post.get('versionCode')}), "
          f"lastUpdateTime {post.get('lastUpdateTime')}, recorded {rec['sha256'][:12]}…")
    # Provisioning the app needs to work on its own after this install (the
    # HC Sync updater needs an appops grant to open the on-watch installer).
    # The install is already recorded; a failed step is reported as an
    # incomplete provisioning, not as a failed install.
    for command in project.post_install:
        r = transport.shell(command, timeout=30)
        text = (r.stdout + "\n" + r.stderr).strip()
        if r.ok and "Failure" not in text:
            print(f"  post-install: {command} — ok"
                  + (f" ({util.short(text, 80)})" if text else ""))
        else:
            print(f"  post-install FAILED: {command} — {util.short(text, 140)}")
            return False
    if args.launch:
        comp = project.launch_component()
        r = transport.shell(f"am start -n {comp}", timeout=30)
        print("  launched" if r.ok else f"  launch failed: {util.short(r.stderr, 100)}")
    return True


def _uninstall_first(status: "scan.ProjectStatus", transport, args) -> bool:
    project = status.project
    print("  install refused: the watch has this app signed with a different key.")
    print(f"  uninstalling first would drop: {project.uninstall_risk}")
    if not args.uninstall:
        print("  not uninstalling. Re-run with --uninstall only after the person accepts that loss.")
        return False
    print(f"  uninstalling {project.package} ...")
    r = transport.shell(f"pm uninstall {project.package}", timeout=60)
    text = (r.stdout + " " + r.stderr).strip()
    if not r.ok or "Failure" in text:
        print(f"  uninstall failed: {util.short(text, 140)}")
        return False
    return True


def _print_install_summary(result: "scan.ScanResult") -> None:
    print("\nstate on the watch now:")
    for s in result.statuses:
        tag, detail = _verdict(s)
        print(f"  {s.project.id:<18} {_installed_text(s):<18} {tag}"
              + (f" — {util.short(detail, 80)}" if detail and tag != "current" else ""))


def cmd_build(args) -> int:
    config = load_config()
    for key in args.projects:
        try:
            project = config.project(key)
        except KeyError:
            print(f"unknown project: {key}", file=sys.stderr)
            return EXIT_USAGE
        if not project.build:
            print(f"{project.id}: no local build — this project's watch APK is built elsewhere "
                  f"({project.notes or 'see its README'})")
            continue
        cwd = project.root / project.build_cwd
        if not cwd.is_dir():
            print(f"{project.id}: build directory does not exist: {cwd}", file=sys.stderr)
            return EXIT_FAIL
        env = os.environ.copy()
        env.update(project.build_env)
        print(f"{project.id}: cd {cwd} && {project.build}")
        r = util.run(["bash", "-lc", project.build], timeout=1800, cwd=str(cwd))
        if not r.ok:
            print(r.stdout[-3000:])
            print(r.stderr[-3000:], file=sys.stderr)
            print(f"{project.id}: build failed (exit {r.returncode})")
            return EXIT_FAIL
        artifact = projectreg.desired_artifact(project)
        if artifact.info:
            print(f"{project.id}: built {artifact.info.versionName} ({artifact.info.versionCode}), "
                  f"{artifact.info.path}")
        else:
            print(f"{project.id}: build reported success but no APK was found")
            return EXIT_FAIL
    return EXIT_OK


def cmd_device(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    discovery = _connect(config, watch, data, address=args.address)
    state_mod.save(data)
    if not discovery.route:
        print(f"{watch.label} is not reachable")
        _print_attempts(discovery)
        return EXIT_UNREACHABLE
    t = discovery.route.transport
    props = discovery.route.props
    packages = adb.installed_packages(t)
    known = {p.package for p in config.projects}
    info = {
        "route": discovery.route.via,
        "serial": discovery.route.serial,
        "model": props.get("model"),
        "characteristics": props.get("characteristics"),
        "release": props.get("release"),
        "sdk": props.get("sdk"),
        "serialno": props.get("serialno"),
        "battery": adb.battery(t),
        "screen_off_timeout": adb.screen_timeout(t),
        "free_kb": adb.free_space(t),
        "networks": adb.ip_addresses(t),
        "third_party_packages": packages,
        "other_packages": [p for p in packages if p not in known],
    }
    if args.json:
        print(json.dumps(info, indent=2, ensure_ascii=False))
        return EXIT_OK
    print(f"{watch.label}")
    print(f"  route      {discovery.route.via} — {t.describe()}")
    print(f"  model      {info['model']} ({info['characteristics']})")
    print(f"  android    {info['release']} (SDK {info['sdk']})")
    print(f"  serial     {info['serialno']}")
    print(f"  battery    {_battery_text(info)}")
    print(f"  screen     {info['screen_off_timeout']} ms")
    if info["free_kb"]:
        print(f"  storage    {info['free_kb'] / 1024 / 1024:.1f} GB free")
    for n in info["networks"]:
        print(f"  network    {n['ip']} ({n['iface']})")
    print(f"  packages   {len(info['third_party_packages'])} third-party "
          f"({len(info['third_party_packages']) - len(info['other_packages'])} watch projects)")
    if info["other_packages"]:
        shown = ", ".join(info["other_packages"][:10])
        more = "" if len(info["other_packages"]) <= 10 else f", +{len(info['other_packages']) - 10} more"
        print(f"  other      {shown}{more}")
    return EXIT_OK


def cmd_shot(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    discovery = _connect(config, watch, data, address=args.address)
    state_mod.save(data)
    if not discovery.route:
        print(f"{watch.label} is not reachable")
        _print_attempts(discovery)
        return EXIT_UNREACHABLE
    t = discovery.route.transport
    out = Path(args.path or f"/tmp/watch-{time.strftime('%Y%m%d-%H%M%S')}.png")
    out.parent.mkdir(parents=True, exist_ok=True)
    for _ in range(3):
        r = t.screencap()
        if len(r.stdout_bytes) > 1000:
            out.write_bytes(r.stdout_bytes)
            print(str(out))
            return EXIT_OK
        # A zero-byte PNG with a successful exit is what a locked or sleeping
        # watch returns. Wake and retry; do not report a blank screen as real.
        t.shell("input keyevent KEYCODE_WAKEUP", timeout=15)
        time.sleep(2)
    print("screencap kept coming back empty — the watch is asleep, locked, or off the wrist")
    return EXIT_FAIL


def cmd_rotation(args) -> int:
    """Show, and optionally clear, a stuck display rotation.

    The failure this exists for: the watch comes off the charger still locked
    to rotation 1, so everything is 90° sideways. A screenshot cannot confirm
    the fix — screencap returns the pre-rotation framebuffer — so the command
    reports the setting itself and says so.
    """
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    discovery = _connect(config, watch, data, address=args.address)
    state_mod.save(data)
    if not discovery.route:
        print(f"{watch.label} is not reachable")
        _print_attempts(discovery)
        return EXIT_UNREACHABLE
    t = discovery.route.transport

    before = adb.rotation_state(t)
    changed = False
    if args.fix or args.lock is not None:
        wanted = 0 if args.fix else args.lock
        r = adb.set_rotation(t, wanted)
        if not r.ok:
            print(f"could not set rotation: {util.short(r.stderr or r.stdout, 200)}")
            return EXIT_FAIL
        changed = True
    after = adb.rotation_state(t) if changed else before

    if args.json:
        print(json.dumps({
            "route": discovery.route.via,
            "before": before,
            "after": after,
            "changed": changed,
        }, indent=2, ensure_ascii=False))
    else:
        print(f"{watch.label}")
        if changed and not before.get("normal") and after.get("normal"):
            print(f"  rotation   {_rotation_text(before)}")
            print(f"  fixed      {_rotation_text(after)}")
        else:
            print(f"  rotation   {_rotation_text(after)}")
            if changed:
                print(f"  note       it was {_rotation_text(before)}")
            elif not after.get("normal"):
                print("  fix        watchctl rotation --fix")
        if after.get("error"):
            print(f"  error      {after['error']}")

    if after.get("error"):
        return EXIT_FAIL
    if args.fix and not after.get("normal"):
        return EXIT_FAIL
    return EXIT_OK


def cmd_open(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    try:
        project = config.project(args.project)
    except KeyError:
        print(f"unknown project: {args.project}", file=sys.stderr)
        return EXIT_USAGE
    discovery = _connect(config, watch, data, address=args.address)
    state_mod.save(data)
    if not discovery.route:
        print(f"{watch.label} is not reachable")
        _print_attempts(discovery)
        return EXIT_UNREACHABLE
    comp = project.launch_component()
    extra = " ".join(shlex.quote(a) for a in project.launch_args)
    cmd = f"am start -n {comp}" + (f" {extra}" if extra else "")
    r = discovery.route.transport.shell(cmd, timeout=30)
    if not r.ok:
        print(f"launch failed: {util.short(r.stderr or r.stdout, 200)}")
        return EXIT_FAIL
    print(f"opened {project.name} on {watch.label}")
    return EXIT_OK


def cmd_routes(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    phone = config.phone
    print(f"phone route: {phone.label} — {phone.ssh_user}@{phone.tailscale_ip}:{phone.ssh_port}")
    print(f"  adb on the phone: {phone.adb}")
    ok, hint = routes.phone_route_ok(phone)
    print(f"  ssh now: {'ok' if ok else 'down — ' + hint}")
    ws = data.get("watches", {}).get(watch.id, {})
    print(f"\n{watch.label} ({watch.model})")
    if ws.get("last_seen"):
        print(f"  last seen: {util.human_time(ws.get('last_seen'))} ({util.human_age(ws.get('last_seen'))})")
    else:
        print("  last seen: never")
    print(f"  last route: {ws.get('last_route') or 'never'}")
    print("  learned addresses (ip:port rotates):")
    learned = sorted(ws.get("addresses", []), key=lambda e: e.get("seen") or "", reverse=True)
    if not learned:
        print("    none yet — the first successful connection records one")
    for e in learned:
        print(f"    {e['address']:<28} via {e.get('via'):<10} {util.human_age(e.get('seen'))}")
    print("  configured seeds:")
    for e in watch.known_addresses:
        print(f"    {e.get('address'):<28} {e.get('note', '')}")
    nets = ws.get("networks") or []
    if nets:
        print("  watch's own interfaces when last seen:")
        for n in nets:
            print(f"    {n['ip']} ({n['iface']})")
    print("\nThe wireless-debugging port rotates; mDNS is how it is found without reading the screen.")
    print("A bare IP is not a route. If mDNS does not find it, open Wireless debugging on the watch")
    print("and pass the ip:port from that screen with `watchctl connect --address ip:port`.")
    return EXIT_OK


def cmd_brief(args) -> int:
    """The one line a SessionStart hook injects. Never connects, never fails."""
    try:
        config = load_config()
        data = state_mod.load()
        items = state_mod.pending_for(data)
        if not items:
            return EXIT_OK
        by_watch: dict[str, list[dict]] = {}
        for item in items:
            by_watch.setdefault(item["watch"], []).append(item)
        parts = []
        for wid, watch_items in by_watch.items():
            ws = data.get("watches", {}).get(wid, {})
            label = ws.get("label") or wid
            last = util.human_age(ws.get("last_seen"))
            apps = []
            for item in watch_items:
                inst = item.get("installed") or {}
                des = item.get("desired") or {}
                apps.append(
                    f"{item.get('project', item['package'])} "
                    f"{inst.get('versionName') or '?'}->{des.get('versionName') or '?'}"
                )
            parts.append(f"{label} (last seen {last}): " + ", ".join(apps))
        line = (f"WATCH-MANAGER: {len(items)} watch app install(s) pending — "
                + "; ".join(parts)
                + ". Use the watch-manager agent to connect and offer installation; "
                  "do not install watch APKs directly.")
        print(line)
    except Exception:
        if not args.hook:
            raise
    return EXIT_OK


def cmd_doctor(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    fails = warns = 0

    def check(name: str, ok: bool, detail: str = "", warn: bool = False) -> None:
        nonlocal fails, warns
        if ok:
            print(f"  ok    {name}" + (f" — {detail}" if detail else ""))
        elif warn:
            warns += 1
            print(f"  warn  {name}" + (f" — {detail}" if detail else ""))
        else:
            fails += 1
            print(f"  fail  {name}" + (f" — {detail}" if detail else ""))

    print("watch-manager doctor")
    check("python", True, sys.version.split()[0])
    check("adb", bool(androidtools.adb_path()), androidtools.adb_path())
    check("aapt2", bool(androidtools.build_tool("aapt2")), androidtools.build_tool("aapt2") or "missing")
    check("apksigner", bool(androidtools.build_tool("apksigner")),
          androidtools.build_tool("apksigner") or "missing")
    check("gh", bool(shutil_which("gh")), shutil_which("gh") or "missing", warn=True)
    ok, hint = routes.phone_route_ok(config.phone)
    check("phone ssh", ok, hint if not ok else f"{config.phone.ssh_user}@{config.phone.tailscale_ip}", warn=True)
    ws = data.get("watches", {}).get(watch.id, {})
    check("watch state", bool(ws.get("last_seen")),
          f"last seen {util.human_age(ws.get('last_seen'))}" if ws.get("last_seen")
          else "never scanned", warn=True)
    pend = state_mod.pending_for(data, watch.id)
    print(f"  info  pending installs: {len(pend)}")
    for project in config.projects:
        art = projectreg.local_artifact(project) if project.desired != "release" else projectreg.desired_artifact(project)
        if art.info is None:
            check(f"artifact {project.id}", bool(project.desired == "release"),
                  (art.warnings or ["missing"])[0], warn=True)
        if project.same_signing_as_phone:
            phone_info, source, _w = projectreg.phone_artifact(project)
            if phone_info is None:
                check(f"signing {project.id}", True, "no phone APK to compare", warn=True)
            else:
                match = androidtools.certs_match(art.info, phone_info)
                if match is False:
                    where = "release" if source == "release" else "local (may be a test build)"
                    check(f"signing {project.id}", False,
                          f"watch and phone APKs have different certificates ({where}) — "
                          "Data Layer will be silent")
                elif match is None:
                    check(f"signing {project.id}", True, "could not compare", warn=True)
    timer = _timer_status()
    print(f"  info  scan timer: {timer}")
    if args.connect:
        discovery = _connect(config, watch, data, address=args.address)
        state_mod.save(data)
        if discovery.route:
            result = scan.scan_device(config, watch, data, discovery.route)
            check("watch reachable", True, discovery.route.transport.describe())
            if args.fix and watch.desired_settings:
                _fix_settings(watch, discovery.route.transport, args)
            state_mod.save(data)
        else:
            check("watch reachable", False, discovery.notes[-1] if discovery.notes else "no route")
    if fails:
        print(f"\n{fails} failure(s), {warns} warning(s)")
        return EXIT_FAIL if args.strict else EXIT_OK
    print(f"\nall checks passed" + (f" ({warns} warning(s))" if warns else ""))
    return EXIT_OK


def _fix_settings(watch: WatchConfig, transport, args) -> None:
    wanted = watch.desired_settings.get("screen_off_timeout")
    if wanted is None:
        return
    current = adb.screen_timeout(transport)
    if current == int(wanted):
        print(f"  settings ok — screen_off_timeout is {current}")
        return
    if not args.yes:
        print(f"  settings: screen_off_timeout is {current}, configured {wanted} "
              "— re-run with --yes to put it back")
        return
    adb.set_screen_timeout(transport, int(wanted))
    after = adb.screen_timeout(transport)
    print(f"  settings: screen_off_timeout {current} -> {after}")


def cmd_pair(args) -> int:
    config = load_config()
    phone_ok, hint = routes.phone_route_ok(config.phone)
    if not phone_ok:
        print(f"phone route unavailable: {hint}")
    ok, detail = routes.pair(args.target, args.code, phone_ok=phone_ok, phone=config.phone)
    print(("paired: " if ok else "pairing failed: ") + detail)
    if ok:
        print("now connect with the CONNECT port from the main Wireless debugging screen:")
        print(f"  watchctl connect --address {args.target.split(':')[0]}:<connect-port>")
    return EXIT_OK if ok else EXIT_FAIL


def cmd_timer(args) -> int:
    units = Path.home() / ".config" / "systemd" / "user"
    service = units / "watch-manager.service"
    timer = units / "watch-manager.timer"
    root = Path(__file__).resolve().parent.parent
    if args.action == "install":
        units.mkdir(parents=True, exist_ok=True)
        state_dir().mkdir(parents=True, exist_ok=True)
        service.write_text(
            "[Unit]\n"
            "Description=Watch manager scan (observe only; never installs)\n\n"
            "[Service]\n"
            "Type=oneshot\n"
            f"ExecStart={root}/watchctl scan --quiet\n"
            "Nice=10\n"
            f"StandardOutput=append:{state_dir()}/scan.log\n"
            f"StandardError=append:{state_dir()}/scan.log\n"
        )
        timer.write_text(
            "[Unit]\n"
            "Description=Periodic watch manager scan\n\n"
            "[Timer]\n"
            "OnStartupSec=2min\n"
            "OnUnitActiveSec=30min\n"
            "AccuracySec=1min\n"
            "Unit=watch-manager.service\n\n"
            "[Install]\n"
            "WantedBy=timers.target\n"
        )
        r = util.run(["systemctl", "--user", "daemon-reload"], timeout=20)
        r2 = util.run(["systemctl", "--user", "enable", "--now", "watch-manager.timer"], timeout=20)
        if not (r.ok and r2.ok):
            print(f"could not enable the timer: {util.short(r.stderr or r2.stderr, 200)}")
            return EXIT_FAIL
        print(f"installed {timer}\n  {_timer_status()}")
        return EXIT_OK
    if args.action == "remove":
        util.run(["systemctl", "--user", "disable", "--now", "watch-manager.timer"], timeout=20)
        for p in (timer, service):
            p.unlink(missing_ok=True)
        util.run(["systemctl", "--user", "daemon-reload"], timeout=20)
        print("timer removed")
        return EXIT_OK
    print(f"timer: {_timer_status()}")
    return EXIT_OK


def _timer_status() -> str:
    r = util.run(["systemctl", "--user", "is-active", "watch-manager.timer"], timeout=10)
    enabled = util.run(["systemctl", "--user", "is-enabled", "watch-manager.timer"], timeout=10)
    if not r.ok and "inactive" not in (r.stdout or ""):
        return "not installed"
    return f"{r.stdout.strip() or 'unknown'} / {enabled.stdout.strip() or 'unknown'}"


def cmd_scan(args) -> int:
    config = load_config()
    data = state_mod.load()
    watch = config.watch(args.watch)
    before = {p["package"]: p for p in state_mod.pending_for(data, watch.id)}
    result, discovery = _scan_or_queue(config, watch, data, args.address, quiet=args.quiet)
    after = {p["package"]: p for p in state_mod.pending_for(data, watch.id)}
    if not args.quiet:
        print(_status_report(result, data))
        if not result.route:
            _print_attempts(discovery)
    # A quiet scan is for the timer: it updates state, and says nothing unless
    # the answer changed in a way a person would act on.
    if args.quiet:
        # The timer's stdout is appended to the scan log: one line per run is
        # what makes a month of scans diagnosable.
        state_word = "reachable" if result.reachable else "unreachable"
        line = f"{util.now_iso()} scan: {watch.label} {state_word}; {len(after)} pending"
        new = [k for k in after if k not in before]
        if result.reachable and new:
            line += "; new: " + ", ".join(after[k].get("project", k) for k in new)
        print(line)
    state_mod.save(data)
    # A scan is an observation. An unreachable watch is recorded, not a crash;
    # the systemd timer would otherwise go red every 30 minutes.
    return EXIT_OK


# ── parser ──────────────────────────────────────────────────────────────────

def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="watchctl",
        description="Manage the Wear OS watches: inventory, routes, pending installs.",
    )
    p.add_argument("--version", action="version", version="watchctl 0.1")
    sub = p.add_subparsers(dest="cmd", required=True)

    def add(name, func, help_text):
        sp = sub.add_parser(name, help=help_text)
        sp.set_defaults(func=func)
        return sp

    s = add("status", cmd_status, "what is installed, what is pending, is the watch reachable")
    s.add_argument("--watch")
    s.add_argument("--address", help="ip:port to try first")
    s.add_argument("--offline", action="store_true", help="use only the recorded state")
    s.add_argument("--json", action="store_true")

    s = add("scan", cmd_scan, "connect, refresh the installed map and the pending queue")
    s.add_argument("--watch")
    s.add_argument("--address")
    s.add_argument("--quiet", action="store_true")

    s = add("projects", cmd_projects, "the watch project inventory and what each one does")
    s.add_argument("--watch")
    s.add_argument("--json", action="store_true")

    s = add("pending", cmd_pending, "installs waiting for the watch, with what changed")
    s.add_argument("--watch")
    s.add_argument("--json", action="store_true")

    s = add("changes", cmd_changes, "what changed since the installed build of one project")
    s.add_argument("project")
    s.add_argument("--watch")
    s.add_argument("--json", action="store_true")

    s = add("connect", cmd_connect, "find and connect to the watch over any route")
    s.add_argument("--watch")
    s.add_argument("--address", help="ip:port to try first")
    s.add_argument("--pair", nargs=2, metavar=("IP:PAIR_PORT", "CODE"),
                   help="pair first (the code from the watch's pairing dialog)")
    s.add_argument("--json", action="store_true")

    s = add("pair", cmd_pair, "pair wireless debugging with the watch")
    s.add_argument("target", help="ip:pairing-port from the watch's pairing dialog")
    s.add_argument("code", help="the six-digit code shown on the watch")

    s = add("install", cmd_install, "install watch APKs (the only sanctioned path)")
    s.add_argument("projects", nargs="*")
    s.add_argument("--watch")
    s.add_argument("--all-pending", action="store_true")
    s.add_argument("--address")
    s.add_argument("--yes", action="store_true", help="the person has confirmed the install")
    s.add_argument("--dry-run", action="store_true")
    s.add_argument("--uninstall", action="store_true",
                   help="if the signing key changed, uninstall first (drops app state)")
    s.add_argument("--launch", action="store_true")

    s = add("build", cmd_build, "run a project's own watch build")
    s.add_argument("projects", nargs="+")

    s = add("device", cmd_device, "device details for the connected watch")
    s.add_argument("--watch")
    s.add_argument("--address")
    s.add_argument("--json", action="store_true")

    s = add("shot", cmd_shot, "screenshot the watch (retries through sleep/lock)")
    s.add_argument("path", nargs="?")
    s.add_argument("--watch")
    s.add_argument("--address")

    s = add("rotation", cmd_rotation, "show or clear a stuck 90° display rotation")
    s.add_argument("--watch")
    s.add_argument("--address", help="ip:port to try first")
    g = s.add_mutually_exclusive_group()
    g.add_argument("--fix", action="store_true",
                   help="lock the display back to rotation 0 (the normal pose)")
    g.add_argument("--lock", type=int, choices=[0, 1, 2, 3],
                   help="set an explicit rotation lock (testing only)")
    s.add_argument("--json", action="store_true")

    s = add("open", cmd_open, "open a project's watch app")
    s.add_argument("project")
    s.add_argument("--watch")
    s.add_argument("--address")

    s = add("routes", cmd_routes, "every known route and address to the watch")
    s.add_argument("--watch")

    s = add("brief", cmd_brief, "one line for a SessionStart hook (never connects)")
    s.add_argument("--hook", action="store_true")

    s = add("doctor", cmd_doctor, "check tools, routes, state and signing")
    s.add_argument("--watch")
    s.add_argument("--connect", action="store_true", help="also try the watch")
    s.add_argument("--address")
    s.add_argument("--fix", action="store_true", help="restore configured device settings")
    s.add_argument("--yes", action="store_true")
    s.add_argument("--strict", action="store_true")

    s = add("timer", cmd_timer, "the periodic observe-only scan (systemd user timer)")
    s.add_argument("action", choices=["install", "status", "remove"])

    return p


def shutil_which(name: str) -> str | None:
    import shutil
    return shutil.which(name)


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return args.func(args)
    except BrokenPipeError:
        try:
            sys.stdout.close()
        except Exception:
            pass
        return EXIT_OK
    except KeyboardInterrupt:
        print("interrupted", file=sys.stderr)
        return 130
    except SystemExit:
        raise
    except Exception as e:
        if getattr(args, "cmd", "") == "brief":
            return EXIT_OK
        print(f"watchctl: {e}", file=sys.stderr)
        return EXIT_FAIL
