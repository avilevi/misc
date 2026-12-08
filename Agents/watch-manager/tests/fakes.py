"""Shared test doubles. No device, no network, no adb."""
from __future__ import annotations

from pathlib import Path

from watchman import util
from watchman.config import Config, PhoneConfig, Project, Release, WatchConfig
from watchman.projectreg import Artifact
from watchman.scan import ProjectStatus


class FakeTransport:
    kind = "fake"

    def __init__(self, package_info=None, install_result=None, shell_results=None,
                 install_results=None):
        self.package_info = package_info or {}
        self.install_result = install_result or util.Result(["install"], 0, "Success")
        self.install_results = list(install_results or [])
        self.shell_results = shell_results or {}
        self.commands: list[str] = []
        self.installed: list[Path] = []

    def shell(self, command: str, timeout: float = 30) -> util.Result:
        self.commands.append(command)
        for prefix, result in self.shell_results.items():
            if command.startswith(prefix):
                return result
        return util.Result(["shell"], 0, "")

    def screencap(self, timeout: float = 40) -> util.Result:
        return util.Result(["screencap"], 0, stdout_bytes=b"\x89PNG" + b"x" * 2000)

    def install(self, apk: Path) -> util.Result:
        self.installed.append(apk)
        if self.install_results:
            return self.install_results.pop(0)
        return self.install_result

    def describe(self) -> str:
        return "fake transport"


def make_project(**overrides) -> Project:
    data = dict(
        id="demo",
        name="Demo",
        summary="",
        description="",
        dir=".",
        watch_paths=["."],
        package="com.example.demo",
        activity="com.example.demo.wear.MainActivity",
        apk_paths=["demo.apk"],
        build="",
        version_mode="versioncode",
        same_signing_as_phone=False,
        uninstall_risk="demo state",
    )
    data.update(overrides)
    return Project(**data)


def make_config(project: Project | None = None, **watch_overrides) -> Config:
    project = project or make_project()
    w = dict(
        id="watch",
        label="Test Watch",
        model="SM-L705F",
        characteristics="watch",
        known_addresses=[],
        desired_settings={"screen_off_timeout": 60000},
    )
    w.update(watch_overrides)
    return Config(
        projects=[project],
        phone=PhoneConfig(label="Phone", tailscale_ip="100.0.0.1", ssh_port=8022,
                          ssh_user="u0_a1", adb="adb"),
        watches=[WatchConfig(**w)],
    )


def make_artifact(project: Project, *, version_code=2, version_name="1.2",
                  sha="a" * 64, mtime=1_700_000_000.0, package=None,
                  certs=None, published_at=None, debuggable=False) -> Artifact:
    from watchman.androidtools import ApkInfo
    info = ApkInfo(
        path=str(project.root / "demo.apk"),
        package=package if package is not None else project.package,
        versionCode=version_code,
        versionName=version_name,
        sha256=sha,
        size=1234,
        mtime=mtime,
        certs=certs or ["aa"],
        debuggable=debuggable,
    )
    return Artifact(project, info, "local", published_at=published_at)


def make_status(project: Project, artifact: Artifact, installed: dict | None,
                decision: dict | None = None, build: dict | None = None) -> ProjectStatus:
    if decision is None:
        decision = {"pending": None, "reason": "", "detail": ""}
    if build is None:
        build = {"needs": False, "reason": "", "dirty": 0}
    return ProjectStatus(project, installed, artifact, decision, build)
