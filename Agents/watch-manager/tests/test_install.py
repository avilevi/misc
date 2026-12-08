import argparse
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from watchman import cli, state, util
from watchman.androidtools import ApkInfo
from tests.fakes import FakeTransport, make_artifact, make_project, make_status


def args(**overrides):
    data = dict(uninstall=False, launch=False, yes=True)
    data.update(overrides)
    return argparse.Namespace(**data)


class TestInstallFlow(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ["WATCH_MANAGER_STATE_DIR"] = self.tmp.name
        self.project = make_project(version_mode="versioncode")
        self.artifact = make_artifact(self.project, version_code=8, version_name="1.8")
        self.installed = {"versionCode": 7, "versionName": "1.7",
                          "lastUpdateTime": "2026-11-01 10:00:00"}
        self.status = make_status(self.project, self.artifact, self.installed)
        self.data = state.default_state()
        state.ensure_watch(self.data, "watch")
        state.set_pending(self.data, "watch", self.project.package, {"project": "demo"})
        self.post = {"versionCode": 8, "versionName": "1.8",
                     "lastUpdateTime": "2026-11-17 10:00:00",
                     "firstInstallTime": "2026-11-01 10:00:00"}

    def tearDown(self):
        os.environ.pop("WATCH_MANAGER_STATE_DIR", None)
        self.tmp.cleanup()

    def test_success_records_the_install_and_clears_pending(self):
        t = FakeTransport()
        with mock.patch("watchman.cli.adb.package_info", return_value=self.post):
            ok = cli._install_one(self.status, t, self.data, "watch", args())
        self.assertTrue(ok)
        self.assertEqual(t.installed, [Path(self.artifact.info.path)])
        rec = state.get_app(self.data, "watch", self.project.package)
        self.assertEqual(rec["versionCode"], 8)
        self.assertEqual(rec["sha256"], self.artifact.info.sha256)
        self.assertEqual(state.pending_for(self.data), [])

    def test_unchanged_last_update_is_a_failed_verification(self):
        t = FakeTransport()
        post = dict(self.post, lastUpdateTime=self.installed["lastUpdateTime"])
        with mock.patch("watchman.cli.adb.package_info", return_value=post):
            ok = cli._install_one(self.status, t, self.data, "watch", args())
        self.assertFalse(ok)
        self.assertIsNone(state.get_app(self.data, "watch", self.project.package))

    def test_failed_install_does_not_record(self):
        t = FakeTransport(install_result=util.Result(["install"], 1, "Failure [INSTALL_FAILED_OLDER_SDK]"))
        with mock.patch("watchman.cli.adb.package_info", return_value=self.post):
            ok = cli._install_one(self.status, t, self.data, "watch", args())
        self.assertFalse(ok)
        self.assertIsNone(state.get_app(self.data, "watch", self.project.package))

    def test_key_mismatch_is_not_uninstalled_without_consent(self):
        t = FakeTransport(install_result=util.Result(
            ["install"], 1, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"))
        with mock.patch("watchman.cli.adb.package_info", return_value=self.post):
            ok = cli._install_one(self.status, t, self.data, "watch", args(uninstall=False))
        self.assertFalse(ok)
        self.assertFalse(any("pm uninstall" in c for c in t.commands))

    def test_key_mismatch_with_consent_uninstalls_then_retries(self):
        t = FakeTransport(install_results=[
            util.Result(["install"], 1, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"),
            util.Result(["install"], 0, "Success"),
        ])
        with mock.patch("watchman.cli.adb.package_info", return_value=self.post):
            ok = cli._install_one(self.status, t, self.data, "watch", args(uninstall=True))
        self.assertTrue(ok)
        self.assertTrue(any(c.startswith("pm uninstall") for c in t.commands))
        self.assertEqual(len(t.installed), 2)


    def test_post_install_steps_run_after_a_verified_install(self):
        # HC Sync's appop grant: the install is not complete until the watch
        # app may open its own installer.
        command = "appops set com.example.demo REQUEST_INSTALL_PACKAGES allow"
        project = make_project(version_mode="versioncode", post_install=[command])
        status = make_status(project, make_artifact(project, version_code=8), self.installed)
        t = FakeTransport()
        with mock.patch("watchman.cli.adb.package_info", return_value=self.post):
            ok = cli._install_one(status, t, self.data, "watch", args())
        self.assertTrue(ok)
        self.assertIn(command, t.commands)

    def test_a_failed_post_install_step_is_reported_and_fails(self):
        project = make_project(
            version_mode="versioncode",
            post_install=["appops set com.example.demo REQUEST_INSTALL_PACKAGES allow"],
        )
        status = make_status(project, make_artifact(project, version_code=8), self.installed)
        t = FakeTransport(
            shell_results={"appops set": util.Result(["appops"], 1, "Error: bad op")},
        )
        with mock.patch("watchman.cli.adb.package_info", return_value=self.post):
            ok = cli._install_one(status, t, self.data, "watch", args())
        self.assertFalse(ok)


class TestPreflight(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.project = make_project(version_mode="versioncode")

    def tearDown(self):
        self.tmp.cleanup()

    def test_debug_build_is_refused(self):
        # The watches run release APKs only, whatever a project points at.
        art = make_artifact(self.project, version_code=8, debuggable=True)
        problem = cli._preflight(make_status(self.project, art, {"versionCode": 7}))
        self.assertIn("debug", problem)
        self.assertIn("release", problem)

    def test_debug_build_is_allowed_only_when_the_project_opts_in(self):
        project = make_project(version_mode="hash", allow_debug=True)
        art = make_artifact(project, version_code=1, debuggable=True)
        self.assertIsNone(cli._preflight(make_status(project, art, None)))

    def test_wrong_package_is_refused(self):
        art = make_artifact(self.project, package="com.someone.else")
        ok = cli._preflight(make_status(self.project, art, {"versionCode": 7}))
        self.assertIn("wrong module", ok)

    def test_downgrade_is_refused(self):
        art = make_artifact(self.project, version_code=6)
        problem = cli._preflight(make_status(self.project, art, {"versionCode": 7}))
        self.assertIn("downgrade", problem)

    def test_certificate_mismatch_is_refused(self):
        phone = Path(self.tmp.name) / "phone.apk"
        phone.write_bytes(b"x")
        project = make_project(version_mode="versioncode", same_signing_as_phone=True,
                               phone_apk=str(phone), dir=self.tmp.name)
        art = make_artifact(project, version_code=8, certs=["aaaa"])
        phone_info = ApkInfo(path=str(phone), package=project.package, versionCode=7,
                             versionName="1.7", sha256="b" * 64, size=1, mtime=0,
                             certs=["bbbb"])
        with mock.patch("watchman.cli.androidtools.apk_info", return_value=phone_info):
            problem = cli._preflight(make_status(project, art, {"versionCode": 7}))
        self.assertIn("different certificate", problem)

    def test_matching_certificates_pass(self):
        phone = Path(self.tmp.name) / "phone.apk"
        phone.write_bytes(b"x")
        project = make_project(version_mode="versioncode", same_signing_as_phone=True,
                               phone_apk=str(phone), dir=self.tmp.name)
        art = make_artifact(project, version_code=8, certs=["aaaa"])
        phone_info = ApkInfo(path=str(phone), package=project.package, versionCode=7,
                             versionName="1.7", sha256="b" * 64, size=1, mtime=0,
                             certs=["aaaa"])
        with mock.patch("watchman.cli.androidtools.apk_info", return_value=phone_info):
            problem = cli._preflight(make_status(project, art, {"versionCode": 7}))
        self.assertIsNone(problem)

    def test_missing_artifact_is_refused(self):
        art = make_artifact(self.project)
        art.info = None
        problem = cli._preflight(make_status(self.project, art, None))
        self.assertIsNotNone(problem)


if __name__ == "__main__":
    unittest.main()
