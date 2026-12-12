import contextlib
import io
import os
import tempfile
import unittest

from watchman import cli, state


class TestBrief(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ["WATCH_MANAGER_STATE_DIR"] = self.tmp.name
        self.data = state.default_state()

    def tearDown(self):
        os.environ.pop("WATCH_MANAGER_STATE_DIR", None)
        self.tmp.cleanup()

    def _run(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = cli.main(["brief"])
        return code, out.getvalue().strip()

    def test_nothing_pending_is_silent(self):
        state.save(self.data)
        code, out = self._run()
        self.assertEqual(code, 0)
        self.assertEqual(out, "")

    def test_pending_produces_one_line(self):
        state.ensure_watch(self.data, "watch-ultra", "Galaxy Watch Ultra", "SM-L705F")
        state.set_pending(self.data, "watch-ultra", "com.warden", {
            "project": "warden",
            "installed": {"versionName": "1.7"},
            "desired": {"versionName": "1.8"},
        })
        state.save(self.data)
        code, out = self._run()
        self.assertEqual(code, 0)
        self.assertIn("WATCH-MANAGER", out)
        self.assertIn("warden 1.7->1.8", out)
        self.assertIn("watch-manager agent", out)
        self.assertNotIn("\n", out)

    def test_missing_state_is_silent(self):
        code, out = self._run()
        self.assertEqual(code, 0)
        self.assertEqual(out, "")


class TestOfflineCommands(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ["WATCH_MANAGER_STATE_DIR"] = self.tmp.name

    def tearDown(self):
        os.environ.pop("WATCH_MANAGER_STATE_DIR", None)
        self.tmp.cleanup()

    def _run(self, argv):
        out = io.StringIO()
        err = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = cli.main(argv)
        return code, out.getvalue(), err.getvalue()

    def test_projects_lists_all_five(self):
        code, out, _ = self._run(["projects"])
        self.assertEqual(code, 0)
        for name in ("Parking reminder", "Wrist terminal", "Warden", "FamilyLink Watch", "HC Sync"):
            self.assertIn(name, out)

    def test_pending_empty(self):
        code, out, _ = self._run(["pending"])
        self.assertEqual(code, 0)
        self.assertIn("no pending", out)

    def test_status_offline_never_claims_installed(self):
        code, out, _ = self._run(["status", "--offline"])
        self.assertEqual(code, 0)
        self.assertIn("never been scanned", out)
        self.assertNotIn("not installed", out)

    def test_unknown_project_exits_usage(self):
        code, _, err = self._run(["changes", "nope"])
        self.assertEqual(code, 2)
        self.assertIn("unknown project", err)

    def test_routes_mentions_the_phone_and_lease(self):
        code, out, _ = self._run(["routes"])
        self.assertEqual(code, 0)
        self.assertIn("100.74.154.110", out)
        self.assertIn("192.168.31.141", out)
        self.assertIn("port rotates", out)


if __name__ == "__main__":
    unittest.main()
