"""The project side: what the latest artifact is, whether it is installed,
what has changed since the installed version, and whether it needs a rebuild.

Two version identities are in use because the projects are not uniform:

- `versioncode` — the build scripts bump a counter (Warden's watch, FamilyLink
  Watch, HC Sync from CI). Comparing the numbers is enough.
- `hash` — the wear module hardcodes versionCode 1 (parking-reminder,
  wrist-terminal). The APK's own hash is the identity, with the APK's mtime and
  the device's `lastUpdateTime` as the fallback until the agent has recorded a
  hash itself.
"""
from __future__ import annotations

import json
import os
import shutil
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path

from . import androidtools, util
from .config import MISC_ROOT, Project, state_dir

TOLERANCE_SECONDS = 120

_APK_CACHE: dict[tuple, androidtools.ApkInfo | None] = {}
_RELEASE_CACHE: dict[tuple, dict | None] = {}


@dataclass
class Artifact:
    project: Project
    info: androidtools.ApkInfo | None
    source: str = "local"
    warnings: list[str] = field(default_factory=list)
    published_at: float | None = None

    @property
    def exists(self) -> bool:
        return self.info is not None

    @property
    def reference_time(self) -> float | None:
        """When this artifact was produced, best known.

        For a release, the asset's upload time — not the download time, which
        would make every local edit look older than the artifact.
        """
        if self.published_at:
            return self.published_at
        return self.info.mtime if self.info else None

    def to_json(self) -> dict:
        data = {"source": self.source, "warnings": self.warnings,
                "published_at": self.published_at}
        data.update(self.info.to_json() if self.info else {})
        return data


def _cached_apk_info(path: Path) -> androidtools.ApkInfo | None:
    try:
        st = path.stat()
    except OSError:
        return None
    key = (str(path), st.st_mtime, st.st_size)
    if key not in _APK_CACHE:
        _APK_CACHE[key] = androidtools.apk_info(path)
    return _APK_CACHE[key]


def local_artifact(project: Project) -> Artifact:
    for candidate in project.apk_candidates():
        if candidate.is_file():
            return Artifact(project, _cached_apk_info(candidate), "local")
    return Artifact(project, None, "local", [f"no APK at any of: {', '.join(project.apk_paths)}"])


def _release_cache_dir(project: Project) -> Path:
    assert project.release
    slug = project.release.repo.replace("/", "_")
    return state_dir() / "cache" / "releases" / slug


def _parse_github_time(value: str | None) -> float | None:
    if not value:
        return None
    try:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return dt.timestamp()


def _release_assets(project: Project) -> dict | None:
    assert project.release
    key = (project.release.repo, project.release.tag)
    if key in _RELEASE_CACHE:
        return _RELEASE_CACHE[key]
    r = util.run(
        ["gh", "release", "view", project.release.tag, "-R", project.release.repo,
         "--json", "tagName,assets"],
        timeout=30,
    )
    if not r.ok:
        _RELEASE_CACHE[key] = None
        return None
    try:
        data = json.loads(r.stdout)
    except json.JSONDecodeError:
        data = None
    _RELEASE_CACHE[key] = data
    return data


def _fetch_release_asset(project: Project, asset_name: str) -> tuple[Path | None, float | None, list[str]]:
    """Download (or reuse) one asset from the project's release.

    The fingerprint is the asset's name, size and upload time. A rebuilt asset
    with the same name is picked up; a cached file is not trusted by mtime.
    """
    assert project.release
    warnings: list[str] = []
    if not shutil.which("gh"):
        return None, None, ["gh is not installed"]
    cache = _release_cache_dir(project)
    cache.mkdir(parents=True, exist_ok=True)
    data = _release_assets(project)
    if not data:
        return None, None, [f"could not read the {project.release.tag} release of {project.release.repo}"]
    asset = next((a for a in data.get("assets", []) if a.get("name") == asset_name), None)
    if not asset:
        return None, None, [f"the release has no {asset_name}"]
    asset_path = cache / asset_name
    meta_path = cache / f".{asset_name}.json"
    fingerprint = {
        "name": asset.get("name"),
        "size": asset.get("size"),
        "updatedAt": asset.get("updatedAt"),
    }
    published = _parse_github_time(asset.get("updatedAt"))
    try:
        meta = json.loads(meta_path.read_text())
    except (OSError, json.JSONDecodeError):
        meta = {}
    if asset_path.is_file() and meta.get("fingerprint") == fingerprint:
        return asset_path, published, warnings
    r = util.run(
        ["gh", "release", "download", project.release.tag, "-R", project.release.repo,
         "-p", asset_name, "-D", str(cache), "--clobber"],
        timeout=180,
    )
    if not r.ok or not asset_path.is_file():
        warnings.append(f"download of {asset_name} failed: {util.short(r.stderr or r.stdout, 160)}")
        return None, published, warnings
    meta_path.write_text(json.dumps({"fingerprint": fingerprint}, indent=2) + "\n")
    return asset_path, published, warnings


def release_artifact(project: Project) -> Artifact:
    assert project.release
    path, published, warnings = _fetch_release_asset(project, project.release.asset)
    if path is None:
        # Do NOT fall back to a local build for a release project: a local
        # gradle build here can be debug-signed or carry a scaffolding version
        # (HC's checkout once produced versionCode 9999). Nothing is safer than
        # installing the wrong thing.
        warnings = warnings or [f"the release has no {project.release.asset}"]
        return Artifact(project, None, "release", warnings)
    return Artifact(project, _cached_apk_info(path), "release", warnings, published_at=published)


def phone_artifact(project: Project) -> tuple[androidtools.ApkInfo | None, str, list[str]]:
    """The phone APK to compare signing against.

    For a release project this must be the release's own phone asset, not a
    local build: a local gradle build can be signed with a throwaway key and
    would make a perfectly good watch APK look incompatible.
    """
    warnings: list[str] = []
    if project.release and project.release.phone_asset:
        path, _published, warnings = _fetch_release_asset(project, project.release.phone_asset)
        if path is not None:
            return _cached_apk_info(path), "release", warnings
        # A local phone build is not the release and may use a different key.
        # Comparing against it would refuse a good watch APK; say "cannot tell".
        return None, "missing", warnings or ["the release phone APK could not be fetched"]
    phone_path = project.phone_apk_path()
    if phone_path and phone_path.is_file():
        return _cached_apk_info(phone_path), "local", warnings
    return None, "missing", warnings or ["no phone APK to compare"]


def desired_artifact(project: Project) -> Artifact:
    if project.desired == "release" and project.release:
        return release_artifact(project)
    return local_artifact(project)


# ── installed vs desired ────────────────────────────────────────────────────

def _last_update_epoch(installed: dict | None) -> float | None:
    value = (installed or {}).get("lastUpdateTime")
    if not value:
        return None
    try:
        dt = datetime.strptime(value, "%Y-%m-%d %H:%M:%S")
    except ValueError:
        return None
    return dt.timestamp()


def _installed_at_epoch(installed: dict | None) -> float | None:
    for key in ("installed_at", "lastUpdateTime"):
        value = (installed or {}).get(key)
        if not value:
            continue
        dt = util.parse_iso(value) if "T" in value else None
        if dt:
            return dt.timestamp()
        try:
            return datetime.strptime(value, "%Y-%m-%d %H:%M:%S").timestamp()
        except ValueError:
            continue
    return None


def pending_decision(project: Project, installed: dict | None,
                     artifact: Artifact) -> dict:
    """Should this watch app be installed, and why.

    `installed` is the state record: versionCode, versionName, lastUpdateTime,
    and — once the agent has installed it — sha256 and commit.
    """
    if artifact.info is None:
        return {"pending": None, "reason": "no artifact",
                "detail": (artifact.warnings or ["nothing built"])[0]}

    if installed is None:
        return {"pending": True, "reason": "not installed",
                "detail": f"{project.name} is not on the watch"}

    info = artifact.info
    installed_code = installed.get("versionCode")
    installed_name = installed.get("versionName") or "?"

    if project.version_mode == "versioncode":
        if info.versionCode is None or installed_code is None:
            return {"pending": None, "reason": "cannot compare",
                    "detail": "one side has no versionCode"}
        if info.versionCode > installed_code:
            return {"pending": True, "reason": "newer versionCode",
                    "detail": f"installed {installed_name} ({installed_code}); "
                              f"artifact {info.versionName} ({info.versionCode})"}
        if info.versionCode < installed_code:
            return {"pending": False, "reason": "installed is newer",
                    "detail": f"the watch has {installed_name} ({installed_code}), "
                              f"newer than the artifact {info.versionName} ({info.versionCode})"}
        return {"pending": False, "reason": "same versionCode",
                "detail": f"both are {installed_name} ({installed_code})"}

    # hash mode
    recorded = installed.get("sha256")
    if recorded and recorded == info.sha256:
        return {"pending": False, "reason": "same build", "detail": "identical APK hash"}
    if recorded and recorded != info.sha256:
        return {"pending": True, "reason": "artifact changed",
                "detail": "the built APK differs from the one the agent installed"}

    if info.versionCode is not None and installed_code is not None and info.versionCode > installed_code:
        return {"pending": True, "reason": "newer versionCode",
                "detail": f"installed {installed_code}; artifact {info.versionCode}"}

    last_update = _last_update_epoch(installed)
    if last_update is not None and info.mtime is not None:
        if info.mtime > last_update + TOLERANCE_SECONDS:
            return {"pending": True, "reason": "artifact newer than install",
                    "detail": (f"APK built {datetime.fromtimestamp(info.mtime):%Y-%m-%d %H:%M}, "
                               f"watch reports last update {installed.get('lastUpdateTime')}")}
        return {"pending": False, "reason": "installed build is current",
                "detail": "the watch's last update is at least as new as the APK"}

    return {"pending": None, "reason": "no baseline",
            "detail": "no recorded hash and no device timestamp to compare"}


# ── git: what changed / does it need a rebuild ─────────────────────────────

SKIP_DIRS = {"build", ".gradle", ".git", "node_modules", ".idea", "captures", ".kotlin"}


def is_git_repo(project: Project) -> bool:
    r = util.run(["git", "rev-parse", "--is-inside-work-tree"], cwd=str(project.root))
    return r.ok and r.stdout.strip() == "true"


def _paths(project: Project) -> list[str]:
    return project.watch_paths or ["."]


def newest_source_file(project: Project) -> tuple[float, str] | None:
    """Newest source file under the watch paths, ignoring build output.

    Commit times are the wrong signal for "the artifact is out of date": a
    build usually happens *before* the commit that records it, so a commit
    newer than the APK is normal even when the APK contains it. File mtimes
    answer the question actually asked — has anyone edited a source file since
    this artifact was produced?
    """
    best: tuple[float, str] | None = None
    for rel in _paths(project):
        base = project.root / rel
        if not base.exists():
            continue
        if base.is_file():
            candidates = [base]
        else:
            candidates = []
            for root, dirs, files in os.walk(base):
                dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
                for name in files:
                    candidates.append(Path(root) / name)
        for path in candidates:
            try:
                mtime = path.stat().st_mtime
            except OSError:
                continue
            if best is None or mtime > best[0]:
                try:
                    shown = str(path.relative_to(project.root))
                except ValueError:
                    shown = str(path)
                best = (mtime, shown)
    return best


def _git(project: Project, args: list[str], timeout: float = 20) -> util.Result:
    return util.run(["git"] + args, cwd=str(project.root), timeout=timeout)


def last_source_change(project: Project) -> tuple[int | None, str]:
    if not is_git_repo(project):
        return None, "not a git repository"
    r = _git(project, ["log", "-1", "--format=%ct%x09%h%x09%s", "--"] + _paths(project))
    if not r.ok or not r.stdout.strip():
        return None, "no commits touch the watch paths"
    first = r.stdout.strip().splitlines()[0].split("\t")
    try:
        return int(first[0]), f"{first[1]} {first[2]}"
    except (ValueError, IndexError):
        return None, ""


def _display_path(project: Project, line: str) -> str:
    """Porcelain paths are repo-root relative; show them relative to the project."""
    if len(line) < 4:
        return line
    status, path = line[:2], line[3:].strip()
    try:
        prefix = str(project.root.relative_to(MISC_ROOT)).strip("/") + "/"
        if prefix != "./" and path.startswith(prefix):
            path = path[len(prefix):]
    except ValueError:
        pass
    return f"{status} {path}"


def dirty_changes(project: Project) -> list[str]:
    if not is_git_repo(project):
        return []
    r = _git(project, ["status", "--porcelain", "--"] + _paths(project))
    if not r.ok:
        return []
    return [_display_path(project, line) for line in r.stdout.splitlines() if line.strip()]


def build_state(project: Project, artifact: Artifact) -> dict:
    """Is a rebuild/publish needed before there is anything to install?"""
    if not is_git_repo(project):
        return {"needs": False, "reason": "not a git repository", "dirty": 0,
                "last_change": None, "last_change_text": ""}
    dirty = dirty_changes(project)
    newest = newest_source_file(project)
    reference = artifact.reference_time
    if artifact.info is None:
        return {"needs": True, "reason": "no build artifact",
                "dirty": len(dirty), "last_change": newest[0] if newest else None,
                "last_change_text": newest[1] if newest else ""}
    if dirty:
        return {"needs": True,
                "reason": f"{len(dirty)} uncommitted change(s) under {', '.join(_paths(project))}",
                "dirty": len(dirty), "last_change": newest[0] if newest else None,
                "last_change_text": newest[1] if newest else "",
                "paths": [line[3:].strip() for line in dirty[:6]]}
    if newest and reference and newest[0] > reference + TOLERANCE_SECONDS:
        verb = "publish" if project.desired == "release" else "rebuild"
        return {"needs": True,
                "reason": f"{newest[1]} is newer than the artifact — needs a {verb}",
                "dirty": 0, "last_change": newest[0], "last_change_text": newest[1]}
    return {"needs": False, "reason": "artifact is current with the source",
            "dirty": 0, "last_change": newest[0] if newest else None,
            "last_change_text": newest[1] if newest else ""}


# ── change log ──────────────────────────────────────────────────────────────

def _commit_lines(project: Project, args: list[str], limit: int = 10) -> list[str]:
    r = _git(project, ["log"] + args + ["--no-decorate", f"-{limit}", "--format=%h %s", "--"] + _paths(project))
    if not r.ok:
        return []
    return [line.strip() for line in r.stdout.splitlines() if line.strip()]


def changes(project: Project, installed: dict | None) -> dict:
    """Commits and working-tree changes since the installed build.

    The commit is recorded by the agent at install time. Before the agent has
    ever installed this app, fall back to the device's `lastUpdateTime` as a
    date — which is honest but coarser, and says so.
    """
    result = {
        "baseline": None,
        "commits": [],
        "dirty": [],
        "other_commits": 0,
        "note": "",
    }
    if not is_git_repo(project):
        result["note"] = "not a git repository"
        return result

    commit = (installed or {}).get("commit")
    release_at = (installed or {}).get("release_published_at")
    if commit:
        result["baseline"] = f"commit {commit}"
        result["commits"] = _commit_lines(project, [f"{commit}..HEAD"])
    elif release_at:
        dt = util.parse_iso(release_at)
        since = (dt or datetime.fromtimestamp(0)).strftime("%Y-%m-%d %H:%M:%S")
        result["baseline"] = f"release published {since} (no local commit recorded)"
        result["commits"] = _commit_lines(project, [f"--since={since}"])
    else:
        epoch = _last_update_epoch(installed) or _installed_at_epoch(installed)
        if epoch:
            since = datetime.fromtimestamp(epoch).strftime("%Y-%m-%d %H:%M:%S")
            result["baseline"] = f"installed {since} (no commit recorded)"
            result["commits"] = _commit_lines(project, [f"--since={since}"])
        else:
            result["baseline"] = "no installed baseline"
            result["note"] = "install it once through watch-manager to get a commit-level diff"

    if result["baseline"] and result["baseline"].startswith("commit"):
        try:
            since_full = _git(project, ["rev-parse", commit]).stdout.strip()
            all_commits = _git(project, ["rev-list", "--count", f"{since_full}..HEAD"])
            in_paths = _git(project, ["rev-list", "--count", f"{since_full}..HEAD", "--"] + _paths(project))
            if all_commits.ok and in_paths.ok:
                result["other_commits"] = max(0, int(all_commits.stdout.strip() or 0) - int(in_paths.stdout.strip() or 0))
        except ValueError:
            pass

    dirty = dirty_changes(project)
    result["dirty"] = [line for line in dirty[:8]]
    result["dirty_count"] = len(dirty)
    if dirty and not result["commits"]:
        result["note"] = "the change is uncommitted work in the watch paths"
    return result
