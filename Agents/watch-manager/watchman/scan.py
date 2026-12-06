"""Turning a live watch into state, and state into the pending queue.

The scan is deliberately forgiving: one failed `dumpsys` (the screen slept, the
wireless-debugging port died half-way) must not wipe what is known about the
watch. Only a positive answer from the device changes a package record.
"""
from __future__ import annotations

from dataclasses import dataclass, field

from . import adb, projectreg, state as state_mod, util
from .config import Config, Project, WatchConfig
from .routes import Route


@dataclass
class ProjectStatus:
    project: Project
    installed: dict | None
    artifact: projectreg.Artifact
    decision: dict
    build: dict
    baseline_known: bool = True

    @property
    def pending(self) -> bool:
        return bool(self.decision.get("pending"))


@dataclass
class ScanResult:
    watch: WatchConfig
    route: Route | None
    device: dict = field(default_factory=dict)
    statuses: list[ProjectStatus] = field(default_factory=list)
    unknown_packages: list[str] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    reachable: bool = False

    def pending(self) -> list[ProjectStatus]:
        return [s for s in self.statuses if s.pending]


def _current_git_commit(project: Project) -> str | None:
    if not projectreg.is_git_repo(project):
        return None
    r = util.run(["git", "rev-parse", "--short", "HEAD"], cwd=str(project.root))
    return r.stdout.strip() or None if r.ok else None


def _apply_pending(data: dict, watch_id: str, status: ProjectStatus) -> None:
    decision = status.decision
    record = None
    if decision.get("pending") is True:
        info = status.artifact.info
        record = {
            "project": status.project.id,
            "package": status.project.package,
            "reason": decision.get("reason", ""),
            "detail": decision.get("detail", ""),
            "desired": {
                "versionCode": info.versionCode if info else None,
                "versionName": info.versionName if info else None,
                "sha256": info.sha256 if info else None,
                "path": info.path if info else None,
                "mtime": info.mtime if info else None,
            },
            "installed": {
                "versionCode": (status.installed or {}).get("versionCode"),
                "versionName": (status.installed or {}).get("versionName"),
                "lastUpdateTime": (status.installed or {}).get("lastUpdateTime"),
            },
        }
    elif decision.get("pending") is False:
        record = None
    else:
        return  # cannot tell: leave a previously queued update alone
    state_mod.set_pending(data, watch_id, status.project.package, record)


def _apply_build_flag(data: dict, watch_id: str, status: ProjectStatus) -> None:
    state_mod.set_project_flag(
        data, watch_id, status.project.id, "needs_build", bool(status.build.get("needs"))
    )
    state_mod.set_project_flag(
        data, watch_id, status.project.id, "build_reason", status.build.get("reason", "")
    )


def scan_device(config: Config, watch: WatchConfig, data: dict, route: Route) -> ScanResult:
    result = ScanResult(watch=watch, route=route, reachable=True)
    transport = route.transport
    # A fresh identify is the health check: the route was established seconds
    # or minutes ago, and a dead wireless-debugging link answers every later
    # query with empty output. Bailing out leaves the recorded state intact.
    props = adb.identify(transport)
    if not props.get("model"):
        result.reachable = False
        result.warnings.append(
            "the watch stopped answering after the route was established; state left unchanged")
        return result

    battery = adb.battery(transport)
    timeout_ms = adb.screen_timeout(transport)
    free_kb = adb.free_space(transport)
    networks = adb.ip_addresses(transport)
    packages = adb.installed_packages(transport)

    result.device = {
        "model": props.get("model", ""),
        "characteristics": props.get("characteristics", ""),
        "release": props.get("release", ""),
        "sdk": props.get("sdk"),
        "serialno": props.get("serialno", ""),
        "battery": battery,
        "screen_off_timeout": timeout_ms,
        "free_kb": free_kb,
        "networks": networks,
        "route": route.via,
        "serial": route.serial,
    }
    data_watch = state_mod.ensure_watch(
        data, watch.id, watch.label, props.get("model", "") or watch.model
    )
    data_watch["device"] = result.device
    state_mod.record_networks(data, watch.id, networks)
    if networks:
        data_watch["networks_seen"] = util.now_iso()

    # The configured timeout is the watch's normal 60s. A leftover from a test
    # (600000) is not an error, but it is the user's watch and they did not
    # choose it, so it is reported and can be put back.
    wanted = watch.desired_settings.get("screen_off_timeout")
    if wanted is not None and timeout_ms is not None and int(timeout_ms) != int(wanted):
        result.warnings.append(
            f"screen_off_timeout is {timeout_ms} ms; the configured value is {wanted} ms "
            "— likely left behind by a test (see `watchctl doctor --fix`)"
        )

    known_pkgs = {p.package for p in config.projects}
    result.unknown_packages = [p for p in packages if p not in known_pkgs]
    data_watch["third_party_packages"] = packages

    for project in config.projects:
        info = adb.package_info(transport, project.package)
        previous = state_mod.get_app(data, watch.id, project.package)
        if previous and previous.get("absent"):
            previous = None
        installed_record = None
        query_error = info.get("error") if info is not None else None
        if query_error:
            # Cannot tell: keep the last known record and say so. A failed
            # dumpsys is not "not installed".
            result.warnings.append(f"could not read {project.package}: {query_error}")
            installed_record = previous
        elif info is not None:
            installed_record = dict(info)
            if previous and previous.get("lastUpdateTime") and previous.get("lastUpdateTime") == info.get("lastUpdateTime"):
                # Unchanged since the agent last saw it — keep the identity the
                # agent recorded, which the device cannot tell us (the APK hash).
                for key in ("sha256", "commit", "installed_at", "installed_by",
                            "release_published_at"):
                    if key in previous:
                        installed_record[key] = previous[key]
            elif previous:
                state_mod.add_note(
                    data,
                    f"{watch.id}/{project.id} was updated outside watch-manager "
                    f"({previous.get('lastUpdateTime')} -> {info.get('lastUpdateTime')})",
                )
            state_mod.set_app(data, watch.id, project.package, installed_record)
        else:
            state_mod.set_app(data, watch.id, project.package, {"absent": True,
                                                                "checked": util.now_iso()})
            installed_record = None

        artifact = projectreg.desired_artifact(project)
        if query_error:
            decision = {"pending": None, "reason": "watch did not answer",
                        "detail": query_error}
        else:
            decision = projectreg.pending_decision(project, installed_record, artifact)
        build = projectreg.build_state(project, artifact)
        status = ProjectStatus(project, installed_record, artifact, decision, build,
                               baseline_known=(not query_error) or previous is not None)
        result.statuses.append(status)
        if not query_error:
            _apply_pending(data, watch.id, status)
        _apply_build_flag(data, watch.id, status)

    data_watch["last_seen"] = util.now_iso()
    data_watch["last_route"] = route.via
    data_watch["last_serial"] = route.serial
    data["last_scan"] = util.now_iso()
    data["last_check"] = util.now_iso()
    if route.address:
        state_mod.remember_address(data, watch.id, route.address, route.via)
    return result


def _never_scanned(watch: WatchConfig, data: dict) -> bool:
    ws = data.get("watches", {}).get(watch.id, {})
    return not ws.get("last_seen")


def _unknown_decision() -> dict:
    return {
        "pending": None,
        "reason": "watch never scanned",
        "detail": "connect once to establish what is actually installed",
    }


def scan_offline(config: Config, watch: WatchConfig, data: dict) -> ScanResult:
    """Recompute what is pending from the last known device state.

    This is what makes the promise real: a new watch build can be detected
    while the watch is away, queued, and offered by the next session that sees
    the watch. It never invents a device state.
    """
    result = ScanResult(watch=watch, route=None, reachable=False)
    ws = data.get("watches", {}).get(watch.id, {})
    never = not ws.get("last_seen")
    if never:
        result.warnings.append("this watch has never been scanned; pending state is unknown")
    for project in config.projects:
        installed = state_mod.get_app(data, watch.id, project.package)
        if installed and installed.get("absent"):
            installed = None
        artifact = projectreg.desired_artifact(project)
        decision = _unknown_decision() if never else projectreg.pending_decision(project, installed, artifact)
        build = projectreg.build_state(project, artifact)
        status = ProjectStatus(project, installed, artifact, decision, build,
                               baseline_known=not never)
        result.statuses.append(status)
        _apply_pending(data, watch.id, status)
        _apply_build_flag(data, watch.id, status)
    data["last_check"] = util.now_iso()
    return result


def record_install(data: dict, watch_id: str, status: ProjectStatus, post_info: dict,
                   *, installer: str = "agent") -> dict:
    """Record a verified install. Only call this after reading the device back."""
    assert status.artifact.info is not None
    info = status.artifact.info
    record = {
        "versionCode": post_info.get("versionCode"),
        "versionName": post_info.get("versionName") or info.versionName,
        "lastUpdateTime": post_info.get("lastUpdateTime"),
        "firstInstallTime": post_info.get("firstInstallTime"),
        "sha256": info.sha256,
        "installed_at": util.now_iso(),
        "installed_by": installer,
    }
    if status.artifact.source == "release":
        # A CI-built artifact has no honest local commit: it was built from
        # whatever was pushed. The release's publication time is the baseline.
        if status.artifact.published_at:
            record["release_published_at"] = util.local_iso_from_epoch(
                int(status.artifact.published_at))
    else:
        record["commit"] = _current_git_commit(status.project)
    state_mod.set_app(data, watch_id, status.project.package, record)
    state_mod.set_pending(data, watch_id, status.project.package, None)
    state_mod.set_project_flag(data, watch_id, status.project.id, "needs_build", False)
    state_mod.set_project_flag(data, watch_id, status.project.id, "build_reason", "")
    return record


def statuses_from_state(config: Config, watch: WatchConfig, data: dict) -> list[ProjectStatus]:
    """Project statuses with no device query and no state mutation."""
    out = []
    never = _never_scanned(watch, data)
    for project in config.projects:
        installed = state_mod.get_app(data, watch.id, project.package)
        if installed and installed.get("absent"):
            installed = None
        artifact = projectreg.desired_artifact(project)
        decision = (_unknown_decision() if never
                    else projectreg.pending_decision(project, installed, artifact))
        build = projectreg.build_state(project, artifact)
        out.append(ProjectStatus(project, installed, artifact, decision, build,
                                 baseline_known=not never))
    return out
