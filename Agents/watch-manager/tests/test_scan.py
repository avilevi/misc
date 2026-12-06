import unittest
from unittest import mock

from watchman import scan, state
from watchman.routes import Route
from tests.fakes import FakeTransport, make_artifact, make_config

WATCH_PROPS = {"model": "SM-L705F", "characteristics": "nosdcard,watch", "serialno": "X"}


class TestScanDevice(unittest.TestCase):
    def setUp(self):
        self.project = make_config().projects[0]
        self.config = make_config(self.project)
        self.watch = self.config.watches[0]
        self.data = state.default_state()
        state.ensure_watch(self.data, self.watch.id, self.watch.label, self.watch.model)
        self.route = Route(transport=FakeTransport(), serial="1.2.3.4:5555",
                           via="local", address="1.2.3.4:5555", props=WATCH_PROPS)
        self.artifact = make_artifact(self.project, version_code=8)

    def _patches(self, package_info, artifact=None, build=None, timeout=60000, packages=None):
        return [
            mock.patch("watchman.scan.adb.identify", return_value=WATCH_PROPS),
            mock.patch("watchman.scan.adb.battery", return_value={"level": 70, "charging": True}),
            mock.patch("watchman.scan.adb.screen_timeout", return_value=timeout),
            mock.patch("watchman.scan.adb.free_space", return_value=2_000_000),
            mock.patch("watchman.scan.adb.ip_addresses", return_value=[{"iface": "wlan0", "ip": "192.168.31.236", "prefix": 24}]),
            mock.patch("watchman.scan.adb.installed_packages", return_value=packages or [self.project.package]),
            mock.patch("watchman.scan.adb.package_info", return_value=package_info),
            mock.patch("watchman.scan.projectreg.desired_artifact", return_value=artifact or self.artifact),
            mock.patch("watchman.scan.projectreg.build_state", return_value=build or {"needs": False, "reason": "", "dirty": 0}),
        ]

    def _run(self, patches):
        for p in patches:
            p.start()
        try:
            return scan.scan_device(self.config, self.watch, self.data, self.route)
        finally:
            for p in patches:
                p.stop()

    def test_newer_artifact_is_queued(self):
        result = self._run(self._patches(
            {"versionCode": 7, "versionName": "1.7", "lastUpdateTime": "2026-11-01 10:00:00"}))
        self.assertTrue(result.reachable)
        self.assertTrue(result.pending())
        self.assertEqual(state.pending_for(self.data)[0]["project"], "demo")
        self.assertEqual(self.data["watches"][self.watch.id]["last_seen"][:4], "2026")

    def test_current_artifact_clears_pending(self):
        state.set_pending(self.data, self.watch.id, self.project.package, {"project": "demo"})
        self._run(self._patches(
            {"versionCode": 8, "versionName": "1.8", "lastUpdateTime": "2026-11-16 10:00:00"}))
        self.assertEqual(state.pending_for(self.data, self.watch.id), [])

    def test_absent_app_is_queued(self):
        self._run(self._patches(None))
        self.assertEqual(state.pending_for(self.data)[0]["reason"], "not installed")

    def test_settings_leftover_is_warned(self):
        result = self._run(self._patches(
            {"versionCode": 8, "versionName": "1.8", "lastUpdateTime": "2026-11-16 10:00:00"},
            timeout=600000))
        self.assertTrue(any("screen_off_timeout" in w for w in result.warnings))

    def test_unknown_packages_are_reported(self):
        result = self._run(self._patches(
            {"versionCode": 8, "versionName": "1.8", "lastUpdateTime": "2026-11-16 10:00:00"},
            packages=[self.project.package, "com.google.maps", "com.samsung.foo"]))
        self.assertEqual(result.unknown_packages, ["com.google.maps", "com.samsung.foo"])

    def test_update_outside_the_manager_drops_the_recorded_hash(self):
        state.set_app(self.data, self.watch.id, self.project.package, {
            "versionCode": 7, "versionName": "1.7",
            "lastUpdateTime": "2026-11-01 10:00:00",
            "sha256": "old", "commit": "abc123",
        })
        self._run(self._patches(
            {"versionCode": 8, "versionName": "1.8", "lastUpdateTime": "2026-11-16 10:00:00"}))
        rec = state.get_app(self.data, self.watch.id, self.project.package)
        self.assertNotIn("sha256", rec)
        self.assertNotIn("commit", rec)
        self.assertTrue(any("outside watch-manager" in n["text"] for n in self.data["notes"]))

    def test_dead_link_leaves_state_unchanged(self):
        state.set_app(self.data, self.watch.id, self.project.package,
                      {"versionCode": 7, "versionName": "1.7"})
        with mock.patch("watchman.scan.adb.identify", return_value={"error": "offline"}):
            result = scan.scan_device(self.config, self.watch, self.data, self.route)
        self.assertFalse(result.reachable)
        self.assertEqual(state.get_app(self.data, self.watch.id, self.project.package)["versionCode"], 7)

    def test_package_query_error_keeps_the_previous_record(self):
        state.set_app(self.data, self.watch.id, self.project.package,
                      {"versionCode": 7, "versionName": "1.7",
                       "lastUpdateTime": "2026-11-01 10:00:00", "sha256": "old"})
        result = self._run(self._patches({"error": "timed out"}))
        rec = state.get_app(self.data, self.watch.id, self.project.package)
        self.assertEqual(rec["versionCode"], 7)
        self.assertTrue(any("could not read" in w for w in result.warnings))

    def test_first_scan_query_error_is_unknown_not_absent(self):
        result = self._run(self._patches({"error": "timed out"}))
        self.assertEqual(state.pending_for(self.data), [])
        self.assertFalse(result.statuses[0].baseline_known)

    def test_record_install_sets_identity_and_clears_pending(self):
        state.set_pending(self.data, self.watch.id, self.project.package, {"project": "demo"})
        from watchman.scan import ProjectStatus
        status = ProjectStatus(self.project, None, self.artifact,
                               {"pending": True}, {"needs": True})
        rec = scan.record_install(self.data, self.watch.id, status,
                                  {"versionCode": 8, "versionName": "1.8",
                                   "lastUpdateTime": "2026-11-17 10:00:00"})
        self.assertEqual(rec["sha256"], self.artifact.info.sha256)
        self.assertEqual(state.pending_for(self.data), [])
        self.assertFalse(self.data["watches"][self.watch.id]["projects"]["demo"]["needs_build"])


if __name__ == "__main__":
    unittest.main()
