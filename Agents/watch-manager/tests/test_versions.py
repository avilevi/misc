import unittest

from watchman import projectreg
from tests.fakes import make_artifact, make_project


class TestVersionCodeProjects(unittest.TestCase):
    def setUp(self):
        self.project = make_project(version_mode="versioncode")

    def test_not_installed(self):
        d = projectreg.pending_decision(self.project, None, make_artifact(self.project))
        self.assertTrue(d["pending"])
        self.assertEqual(d["reason"], "not installed")

    def test_newer_version_code(self):
        art = make_artifact(self.project, version_code=8, version_name="1.8")
        d = projectreg.pending_decision(self.project, {"versionCode": 7, "versionName": "1.7"}, art)
        self.assertTrue(d["pending"])

    def test_same_version_code_is_current(self):
        art = make_artifact(self.project, version_code=7, version_name="1.7", sha="b" * 64)
        d = projectreg.pending_decision(self.project, {"versionCode": 7, "versionName": "1.7"}, art)
        self.assertFalse(d["pending"])

    def test_downgrade_is_not_pending(self):
        art = make_artifact(self.project, version_code=6, version_name="1.6")
        d = projectreg.pending_decision(self.project, {"versionCode": 7, "versionName": "1.7"}, art)
        self.assertFalse(d["pending"])
        self.assertEqual(d["reason"], "installed is newer")

    def test_missing_artifact(self):
        art = make_artifact(self.project)
        art.info = None
        d = projectreg.pending_decision(self.project, {"versionCode": 7}, art)
        self.assertIsNone(d["pending"])
        self.assertEqual(d["reason"], "no artifact")


class TestHashProjects(unittest.TestCase):
    def setUp(self):
        self.project = make_project(version_mode="hash")

    def test_same_recorded_hash(self):
        art = make_artifact(self.project, sha="a" * 64)
        d = projectreg.pending_decision(self.project, {"sha256": "a" * 64}, art)
        self.assertFalse(d["pending"])

    def test_different_recorded_hash(self):
        art = make_artifact(self.project, sha="b" * 64)
        d = projectreg.pending_decision(self.project, {"sha256": "a" * 64}, art)
        self.assertTrue(d["pending"])

    def test_no_baseline_uses_apk_time(self):
        # APK built after the watch's last update -> a new build is pending.
        art = make_artifact(self.project, mtime=1_800_000_000.0)
        inst = {"lastUpdateTime": "2026-11-09 17:15:00"}  # earlier than the APK
        d = projectreg.pending_decision(self.project, inst, art)
        self.assertTrue(d["pending"])

    def test_no_baseline_installed_is_newer(self):
        art = make_artifact(self.project, mtime=1_600_000_000.0)
        inst = {"lastUpdateTime": "2026-11-09 17:15:00"}
        d = projectreg.pending_decision(self.project, inst, art)
        self.assertFalse(d["pending"])

    def test_nothing_to_compare(self):
        art = make_artifact(self.project, mtime=1_800_000_000.0)
        d = projectreg.pending_decision(self.project, {}, art)
        self.assertIsNone(d["pending"])
        self.assertEqual(d["reason"], "no baseline")


if __name__ == "__main__":
    unittest.main()
