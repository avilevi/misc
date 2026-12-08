"""Configuration: the project registry and the watch/route table.

`projects.json` is checked in: it describes what each Wear OS project is and
where its watch artifact comes from. `watches.json` is checked in too; it holds
the phone's fixed Tailscale route and every address the watch has ever been
seen at. The *learned* addresses (with their rotating adb ports) live in the
state directory, because ports go stale within minutes and a stale port in a
committed file is a trap for the next session.
"""
from __future__ import annotations

import json
import os
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent          # Agents/watch-manager
MISC_ROOT = Path(
    os.environ.get("WATCH_MANAGER_MISC_ROOT", str(ROOT.parents[1]))
).resolve()
PROJECTS_PATH = Path(os.environ.get("WATCH_MANAGER_PROJECTS", str(ROOT / "projects.json")))
WATCHES_PATH = Path(os.environ.get("WATCH_MANAGER_WATCHES", str(ROOT / "watches.json")))


def state_dir() -> Path:
    override = os.environ.get("WATCH_MANAGER_STATE_DIR")
    if override:
        return Path(override).expanduser().resolve()
    base = os.environ.get("XDG_STATE_HOME") or str(Path.home() / ".local" / "state")
    return Path(base).expanduser() / "watch-manager"


def _read_json(path: Path, default):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        return default
    except json.JSONDecodeError as e:
        raise SystemExit(f"bad JSON in {path}: {e}") from e


@dataclass
class Release:
    repo: str
    tag: str = "latest"
    asset: str = "wear-release.apk"
    version_asset: str = "version.json"
    phone_asset: str | None = None

    @classmethod
    def from_json(cls, data: dict) -> "Release":
        return cls(
            repo=data["repo"],
            tag=data.get("tag", "latest"),
            asset=data.get("asset", "wear-release.apk"),
            version_asset=data.get("version_asset", "version.json"),
            phone_asset=data.get("phone_asset"),
        )


@dataclass
class Project:
    id: str
    name: str
    summary: str
    description: str
    dir: str
    watch_paths: list[str]
    package: str
    activity: str
    apk_paths: list[str]
    build: str
    build_cwd: str = "."
    build_env: dict = field(default_factory=dict)
    version_mode: str = "versioncode"          # versioncode | hash
    desired: str = "local"                     # local | release
    release: Release | None = None
    same_signing_as_phone: bool = True
    phone_apk: str | None = None
    phone_package: str | None = None
    uninstall_risk: str = "watch-local state only"
    notes: str = ""
    component: str = ""                        # optional explicit am start component
    launch_args: list[str] = field(default_factory=list)
    # Release only by default: the manager refuses a debuggable APK unless a
    # project explicitly opts in (wrist-terminal has no release variant).
    allow_debug: bool = False
    # Shell commands to run on the watch after a verified install, e.g. the
    # one-time appops grant HC Sync needs for its in-app updater.
    post_install: list[str] = field(default_factory=list)

    @property
    def root(self) -> Path:
        return (MISC_ROOT / self.dir).resolve()

    def apk_candidates(self) -> list[Path]:
        return [self.root / p for p in self.apk_paths]

    def phone_apk_path(self) -> Path | None:
        if not self.phone_apk:
            return None
        return self.root / self.phone_apk

    def launch_component(self) -> str:
        if self.component:
            return self.component
        return f"{self.package}/{self.activity}"


@dataclass
class WatchConfig:
    id: str
    label: str
    model: str
    characteristics: str = "watch"
    known_addresses: list[dict] = field(default_factory=list)
    desired_settings: dict = field(default_factory=dict)


@dataclass
class PhoneConfig:
    label: str = "phone"
    tailscale_ip: str = ""
    ssh_port: int = 8022
    ssh_user: str = ""
    adb: str = "adb"
    known_wifi_ips: list[str] = field(default_factory=list)


@dataclass
class Config:
    projects: list[Project]
    phone: PhoneConfig
    watches: list[WatchConfig]

    def project(self, key: str) -> Project:
        for p in self.projects:
            if p.id == key or p.package == key:
                return p
        raise KeyError(key)

    def watch(self, key: str | None) -> WatchConfig | None:
        if not key:
            return self.watches[0] if self.watches else None
        for w in self.watches:
            if w.id == key or w.model == key or w.label == key:
                return w
        return None


def _project_from_json(data: dict) -> Project:
    missing = [k for k in ("id", "name", "package", "activity", "apk") if k not in data]
    if missing:
        raise SystemExit(f"project {data.get('id', '?')} is missing: {', '.join(missing)}")
    release = Release.from_json(data["release"]) if data.get("release") else None
    return Project(
        id=data["id"],
        name=data["name"],
        summary=data.get("summary", ""),
        description=data.get("description", data.get("summary", "")),
        dir=data.get("dir", data["id"]),
        watch_paths=list(data.get("watch_paths", [])),
        package=data["package"],
        activity=data["activity"],
        apk_paths=list(data["apk"]),
        build=data.get("build", ""),
        build_cwd=data.get("build_cwd", "."),
        build_env=dict(data.get("build_env", {})),
        version_mode=data.get("version_mode", "versioncode"),
        desired=data.get("desired", "local"),
        release=release,
        same_signing_as_phone=bool(data.get("same_signing_as_phone", True)),
        phone_apk=data.get("phone_apk"),
        phone_package=data.get("phone_package", data["package"]),
        uninstall_risk=data.get("uninstall_risk", "watch-local state only"),
        notes=data.get("notes", ""),
        component=data.get("component", ""),
        launch_args=list(data.get("launch_args", [])),
        allow_debug=bool(data.get("allow_debug", False)),
        post_install=list(data.get("post_install", [])),
    )


def load_config() -> Config:
    pdata = _read_json(PROJECTS_PATH, None)
    if not pdata:
        raise SystemExit(f"no project registry at {PROJECTS_PATH}")
    wdata = _read_json(WATCHES_PATH, None)
    if not wdata:
        raise SystemExit(f"no watch table at {WATCHES_PATH}")

    projects = [_project_from_json(p) for p in pdata.get("projects", [])]
    ids = [p.id for p in projects]
    if len(set(ids)) != len(ids):
        raise SystemExit("duplicate project id in projects.json")
    packages = [p.package for p in projects]
    if len(set(packages)) != len(packages):
        raise SystemExit("two projects claim the same watch package — that would overwrite one with the other")

    phone_data = wdata.get("phone", {})
    phone = PhoneConfig(
        label=phone_data.get("label", "phone"),
        tailscale_ip=phone_data.get("tailscale_ip", ""),
        ssh_port=int(phone_data.get("ssh_port", 8022)),
        ssh_user=phone_data.get("ssh_user", ""),
        adb=phone_data.get("adb", "adb"),
        known_wifi_ips=list(phone_data.get("known_wifi_ips", [])),
    )
    watches = [
        WatchConfig(
            id=w["id"],
            label=w.get("label", w["id"]),
            model=w.get("model", ""),
            characteristics=w.get("characteristics", "watch"),
            known_addresses=list(w.get("known_addresses", [])),
            desired_settings=dict(w.get("desired_settings", {})),
        )
        for w in wdata.get("watches", [])
    ]
    if not watches:
        raise SystemExit("watches.json lists no watches")
    return Config(projects=projects, phone=phone, watches=watches)


def watch_matches(config_watch: WatchConfig, props: dict) -> bool:
    """Is this adb device the configured watch?

    `ro.build.characteristics` is a comma-separated list and the Galaxy Watch
    Ultra reports `nosdcard,watch` — an equality test finds nothing and, worse,
    makes a caller classify the watch as a phone. Substring it is.
    """
    chars = (props.get("characteristics") or "").lower()
    if config_watch.characteristics.lower() not in chars:
        return False
    model = (props.get("model") or "").lower()
    wanted = (config_watch.model or "").lower()
    if wanted and wanted not in model and model not in wanted:
        # Model names have differed between adb transports. The characteristics
        # check is the hard one; the model is a second, narrower check.
        return False
    return True
