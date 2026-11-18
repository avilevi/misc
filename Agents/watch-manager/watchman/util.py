"""Small shared helpers: subprocess, time, formatting.

Everything here is stdlib-only on purpose. The agent has to work on a headless
box with no virtualenv, and a watch manager that needs a package install before
it can tell you the watch is unreachable is worse than useless.
"""
from __future__ import annotations

import subprocess
from dataclasses import dataclass, field
from datetime import datetime, timezone


@dataclass
class Result:
    """The outcome of one command. Never raise for a failed command."""

    argv: list[str]
    returncode: int = 0
    stdout: str = ""
    stderr: str = ""
    timed_out: bool = False
    stdout_bytes: bytes = field(default=b"", repr=False)

    @property
    def ok(self) -> bool:
        return self.returncode == 0

    def text(self) -> str:
        return (self.stdout or "") + (("\n" + self.stderr) if self.stderr else "")


def run(argv: list[str], timeout: float = 20, cwd: str | None = None) -> Result:
    """Run a command and return its result. A timeout is a result, not an exception."""
    try:
        p = subprocess.run(
            argv,
            capture_output=True,
            text=True,
            timeout=timeout,
            cwd=cwd,
            errors="replace",
        )
        return Result(argv, p.returncode, p.stdout or "", p.stderr or "")
    except subprocess.TimeoutExpired as e:
        return Result(
            argv,
            124,
            _decode(e.stdout),
            _decode(e.stderr) or f"timed out after {timeout}s",
            timed_out=True,
        )
    except FileNotFoundError as e:
        return Result(argv, 127, "", str(e))
    except OSError as e:
        return Result(argv, 126, "", str(e))


def run_bytes(argv: list[str], timeout: float = 30, cwd: str | None = None) -> Result:
    """Like run(), but keeps stdout as bytes (screencap is binary)."""
    try:
        p = subprocess.run(argv, capture_output=True, timeout=timeout, cwd=cwd)
        return Result(argv, p.returncode, "", "", stdout_bytes=p.stdout or b"",
                      stderr=_decode(p.stderr))
    except subprocess.TimeoutExpired as e:
        return Result(argv, 124, "", f"timed out after {timeout}s", timed_out=True,
                      stdout_bytes=e.stdout if isinstance(e.stdout, bytes) else b"")
    except FileNotFoundError as e:
        return Result(argv, 127, "", str(e))
    except OSError as e:
        return Result(argv, 126, "", str(e))


def _decode(value) -> str:
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", "replace")
    return str(value)


def now() -> datetime:
    return datetime.now(timezone.utc).astimezone()


def now_iso() -> str:
    return now().isoformat(timespec="seconds")


def parse_iso(value: str | None) -> datetime | None:
    if not value:
        return None
    try:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.astimezone()
    return dt


def human_age(value: str | None) -> str:
    dt = parse_iso(value)
    if dt is None:
        return "never"
    seconds = (now() - dt).total_seconds()
    if seconds < 0:
        return "just now"
    if seconds < 90:
        return f"{int(seconds)}s ago"
    minutes = seconds / 60
    if minutes < 90:
        return f"{int(minutes)}m ago"
    hours = minutes / 60
    if hours < 48:
        return f"{int(hours)}h ago"
    return f"{int(hours / 24)}d ago"


def human_time(value: str | None) -> str:
    dt = parse_iso(value)
    if dt is None:
        return "never"
    return dt.strftime("%Y-%m-%d %H:%M")


def short(text: str | None, limit: int = 60) -> str:
    text = (text or "").strip().replace("\n", " ")
    if len(text) <= limit:
        return text
    return text[: max(0, limit - 1)] + "…"


def local_iso_from_epoch(epoch: int) -> str:
    return datetime.fromtimestamp(epoch, timezone.utc).astimezone().isoformat(timespec="seconds")


def epoch_from_dt(dt: datetime) -> int:
    return int(dt.timestamp())


def coerce_bool(value) -> bool:
    if isinstance(value, bool):
        return value
    return str(value).strip().lower() in {"1", "true", "yes", "on"}
