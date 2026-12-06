"""Two ways to talk to a watch, behind one interface.

`LocalTransport` is ordinary adb on this machine. `PhoneTransport` is the route
that actually works most of the time: ssh to the phone's Termux, then the
phone's adb to the watch. The watch is on the carrier network (or on a rotating
Wi-Fi lease) and this machine cannot reach it; the phone can.

Everything the rest of the program needs is a shell, an install and a binary
screencap, so that is all the interface has.
"""
from __future__ import annotations

import hashlib
import shlex
import shutil
from dataclasses import dataclass
from pathlib import Path

from . import util
from .config import PhoneConfig


class Transport:
    kind = "?"

    def shell(self, command: str, timeout: float = 30) -> util.Result:
        raise NotImplementedError

    def screencap(self, timeout: float = 40) -> util.Result:
        raise NotImplementedError

    def install(self, apk: Path) -> util.Result:
        raise NotImplementedError

    def describe(self) -> str:
        raise NotImplementedError


def ssh_control_path() -> str:
    """One control socket per phone, so a scan is not ten ssh handshakes.

    A watch scan is a dozen short commands; over carrier LTE the handshakes
    dominate. ControlPersist keeps one connection alive between them.
    """
    return str(Path.home() / ".ssh" / "cm-watch-manager-%r@%h:%p")


def ssh_options(phone: PhoneConfig) -> list[str]:
    return [
        "-T",
        "-o", "BatchMode=yes",
        "-o", "ConnectTimeout=8",
        "-o", "ControlMaster=auto",
        "-o", f"ControlPath={ssh_control_path()}",
        "-o", "ControlPersist=60",
        "-p", str(phone.ssh_port),
    ]


@dataclass
class LocalTransport(Transport):
    serial: str
    adb: str = ""
    kind = "local"

    def _run(self, args: list[str], timeout: float = 30, binary: bool = False) -> util.Result:
        from .androidtools import adb_path
        argv = [self.adb or adb_path(), "-s", self.serial] + args
        return util.run_bytes(argv, timeout=timeout) if binary else util.run(argv, timeout=timeout)

    def shell(self, command: str, timeout: float = 30) -> util.Result:
        return self._run(["shell", command], timeout=timeout)

    def shell_bytes(self, command: str, timeout: float = 30) -> util.Result:
        return self._run(["shell", command], timeout=timeout, binary=True)

    def screencap(self, timeout: float = 40) -> util.Result:
        # exec-out, not shell: `adb shell screencap -p` rewrites the PNG's
        # newlines on some transports and the file arrives corrupt. exec-out
        # passes the bytes through untouched.
        return self._run(["exec-out", "screencap", "-p"], timeout=timeout, binary=True)

    def install(self, apk: Path) -> util.Result:
        return self._run(["install", "-r", str(apk)], timeout=240)

    def describe(self) -> str:
        return f"local adb ({self.serial})"


@dataclass
class PhoneTransport(Transport):
    phone: PhoneConfig
    serial: str
    kind = "phone-ssh"

    @property
    def target(self) -> str:
        return f"{self.phone.ssh_user}@{self.phone.tailscale_ip}"

    def ssh_argv(self, remote: str, *, binary: bool = False) -> list[str]:
        return ["ssh"] + ssh_options(self.phone) + [self.target, remote]

    def _remote_adb(self, args: list[str]) -> str:
        return shlex.join([self.phone.adb, "-s", self.serial] + args)

    def shell(self, command: str, timeout: float = 30) -> util.Result:
        remote = self._remote_adb(["shell", command])
        return util.run(self.ssh_argv(remote), timeout=timeout)

    def shell_bytes(self, command: str, timeout: float = 30) -> util.Result:
        remote = self._remote_adb(["exec-out", command])
        return util.run_bytes(self.ssh_argv(remote, binary=True), timeout=timeout)

    def screencap(self, timeout: float = 40) -> util.Result:
        remote = self._remote_adb(["exec-out", "screencap", "-p"])
        return util.run_bytes(self.ssh_argv(remote, binary=True), timeout=timeout)

    def install(self, apk: Path) -> util.Result:
        if not shutil.which("scp"):
            return util.Result(["scp"], 127, "", "scp is not installed")
        remote_dir = "/data/data/com.termux/files/home/.cache/watch-manager"
        safe = "".join(c if c.isalnum() or c in "._-" else "_" for c in apk.name)
        # A prefix from the local path keeps two projects with the same APK
        # basename (parking and HC are both wear-release.apk) from sharing a
        # remote file.
        prefix = hashlib.sha1(str(apk.resolve()).encode()).hexdigest()[:8]
        remote_path = f"{remote_dir}/{prefix}-{safe}"
        mk = util.run(self.ssh_argv(f"mkdir -p {shlex.quote(remote_dir)}"), timeout=20)
        if not mk.ok:
            return mk
        scp = util.run([
            "scp",
            "-o", "BatchMode=yes",
            "-o", "ConnectTimeout=8",
            "-o", f"ControlPath={ssh_control_path()}",
            "-P", str(self.phone.ssh_port),
            str(apk),
            f"{self.target}:{remote_path}",
        ], timeout=240)
        if not scp.ok:
            return scp
        result = util.run(
            self.ssh_argv(self._remote_adb(["install", "-r", remote_path])),
            timeout=240,
        )
        if result.ok and "Success" in result.stdout:
            # Do not let a 20 MB APK per project accumulate in Termux's home.
            util.run(self.ssh_argv(f"rm -f {shlex.quote(remote_path)}"), timeout=20)
        return result

    def describe(self) -> str:
        return f"phone ssh ({self.target} -> adb {self.serial})"


def phone_ssh_probe(phone: PhoneConfig, timeout: float = 10) -> util.Result:
    """Can we open a command on the phone at all?"""
    return util.run(
        ["ssh"] + ssh_options(phone) + [f"{phone.ssh_user}@{phone.tailscale_ip}", "true"],
        timeout=timeout,
    )


def phone_ssh_hint(result: util.Result, phone: PhoneConfig) -> str:
    text = (result.stderr or result.stdout or "").lower()
    if result.returncode == 127:
        return "the ssh client is not installed on this machine"
    if "connection refused" in text:
        return ("the phone is up but Termux's sshd is not listening on port "
                f"{phone.ssh_port} — open Termux on the phone and run `sshd` "
                "(Termux's sshd does not survive a reboot)")
    if "permission denied" in text:
        return "the SSH key is not accepted by Termux; add this machine's key to ~/.ssh/authorized_keys on the phone"
    if "timed out" in text or result.timed_out:
        return "the phone did not answer over Tailscale — it may be asleep or offline"
    if "host key verification failed" in text:
        return "the phone's SSH host key changed; check it before accepting the new one"
    return util.short(result.stderr or result.stdout, 160) or "ssh failed"
