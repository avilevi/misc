"""Reading an APK: package, version, certificate, hash.

Two facts make this module worth having instead of a one-liner:

- A rebuild that does not change `versionCode` (parking-reminder's and
  wrist-terminal's wear modules both hardcode it) can still be a new build.
  The hash is the identity then.
- For the Wearable Data Layer projects the watch and phone APKs must share an
  `applicationId` *and* a signing certificate. The failure mode is silent, so
  it is checked here, before anything is installed, rather than discovered on
  the wrist as "no connection to phone".
"""
from __future__ import annotations

import hashlib
import os
import re
import shutil
from dataclasses import dataclass
from pathlib import Path

from . import util


def _android_home() -> Path | None:
    for candidate in (
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        str(Path.home() / "android-sdk"),
    ):
        if candidate and (Path(candidate) / "build-tools").is_dir():
            return Path(candidate)
    return None


def build_tool(name: str) -> str | None:
    """Newest installed build-tool with this name, or PATH."""
    home = _android_home()
    if home:
        versions = []
        for d in (home / "build-tools").iterdir():
            tool = d / name
            if tool.is_file() and tool.stat().st_mode & 0o111:
                versions.append((d.name, tool))
        if versions:
            versions.sort(key=lambda v: [int(x) if x.isdigit() else x for x in re.split(r"[.\-]", v[0])], reverse=True)
            return str(versions[0][1])
    return shutil.which(name)


def adb_path() -> str:
    """The adb binary, by absolute path when the SDK is where it usually is.

    Absolute matters for the systemd timer: a user unit does not inherit this
    shell's PATH, and `~/android-sdk/platform-tools` is not in the default one.
    """
    home = _android_home()
    if home:
        candidate = home / "platform-tools" / "adb"
        if candidate.is_file():
            return str(candidate)
    return shutil.which("adb") or "adb"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


BADGING_RE = re.compile(
    r"package:\s+name='(?P<package>[^']+)'\s+versionCode='(?P<code>[^']+)'\s+versionName='(?P<name>[^']*)'"
)


def parse_badging(text: str) -> dict:
    m = BADGING_RE.search(text or "")
    if not m:
        return {}
    return {
        "package": m.group("package"),
        "versionCode": _int_or_none(m.group("code")),
        "versionName": m.group("name"),
        # aapt prints this line only for a debug build. It is what tells the
        # installer that an APK is the debug variant even when the file name
        # says "release", so it is read here and refused in _preflight.
        "debuggable": "application-debuggable" in (text or ""),
    }


CERT_RE = re.compile(r"certificate SHA-256 digest:\s*([0-9a-fA-F]+)")


def parse_certs(text: str) -> list[str]:
    """Every signer certificate digest, lower-case, no colons."""
    return sorted({m.group(1).lower() for m in CERT_RE.finditer(text or "")})


def _int_or_none(value):
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


@dataclass
class ApkInfo:
    path: str
    package: str
    versionCode: int | None
    versionName: str
    sha256: str
    size: int
    mtime: float
    certs: list[str]
    # A debug build. The watch (and phone) run release APKs only; the manager
    # refuses to install one of these even if a project points at it.
    debuggable: bool = False

    def to_json(self) -> dict:
        return {
            "path": self.path,
            "package": self.package,
            "versionCode": self.versionCode,
            "versionName": self.versionName,
            "sha256": self.sha256,
            "size": self.size,
            "mtime": self.mtime,
            "certs": self.certs,
            "debuggable": self.debuggable,
        }


def apk_info(path: Path | str, *, with_certs: bool = True) -> ApkInfo | None:
    p = Path(path)
    if not p.is_file():
        return None
    aapt = build_tool("aapt2") or build_tool("aapt")
    badging = {}
    if aapt:
        r = util.run([aapt, "dump", "badging", str(p)], timeout=30)
        badging = parse_badging(r.stdout)
    certs: list[str] = []
    if with_certs:
        signer = build_tool("apksigner")
        if signer:
            r = util.run([signer, "verify", "--print-certs", str(p)], timeout=30)
            certs = parse_certs(r.stdout)
    st = p.stat()
    return ApkInfo(
        path=str(p),
        package=badging.get("package", ""),
        versionCode=badging.get("versionCode"),
        versionName=badging.get("versionName", ""),
        sha256=sha256_file(p),
        size=st.st_size,
        mtime=st.st_mtime,
        certs=certs,
        debuggable=bool(badging.get("debuggable")),
    )


def certs_match(a: ApkInfo | None, b: ApkInfo | None) -> bool | None:
    """None means 'cannot tell' — a missing tool or unsigned APK is not a no."""
    if not a or not b or not a.certs or not b.certs:
        return None
    return a.certs == b.certs
