import contextlib
import io
import json
import unittest
from unittest import mock

from watchman import adb, cli, state, util
from watchman.routes import Discovery, Route
from tests.fakes import FakeTransport, make_config

WATCH_PROPS = {"model": "SM-L705F", "characteristics": "nosdcard,watch", "serialno": "X"}

STUCK = {"raw": "lock 1", "mode": "lock", "locked": True, "rotation": 1,
         "normal": False, "user_rotation": 1, "accelerometer_rotation": 0,
         "error": ""}
NORMAL = {"raw": "lock 0", "mode": "lock", "locked": True, "rotation": 0,
          "normal": True, "user_rotation": 0, "accelerometer_rotation": 0,
          "error": ""}


class TestRotationParsing(unittest.TestCase):
    def test_lock_zero_is_normal(self):
        s = adb.parse_rotation("lock 0\n")
        self.assertTrue(s["normal"])
        self.assertTrue(s["locked"])
        self.assertEqual(s["rotation"], 0)

    def test_lock_one_is_stuck(self):
        s = adb.parse_rotation("lock 1\n")
        self.assertFalse(s["normal"])
        self.assertEqual(s["rotation"], 1)

    def test_free_is_not_normal(self):
        s = adb.parse_rotation("free\n")
        self.assertEqual(s["mode"], "free")
        self.assertFalse(s["normal"])
        self.assertFalse(s["locked"])

    def test_garbage_is_unknown(self):
        s = adb.parse_rotation("no such service\n")
        self.assertEqual(s["mode"], "unknown")
        self.assertFalse(s["normal"])


class TestRotationState(unittest.TestCase):
    def _state(self, stdout):
        t = FakeTransport(shell_results={"echo WM=": util.Result(["shell"], 0, stdout)})
        return adb.rotation_state(t), t

    def test_reads_wm_and_settings(self):
        s, t = self._state("WM=lock 1\nUSER=1\nACCEL=0\n")
        self.assertEqual(s["rotation"], 1)
        self.assertEqual(s["user_rotation"], 1)
        self.assertEqual(s["accelerometer_rotation"], 0)
        self.assertFalse(s["normal"])
        self.assertTrue(t.commands[0].startswith("echo WM="))

    def test_falls_back_to_settings_when_wm_is_unavailable(self):
        s, _ = self._state("WM=\nUSER=1\nACCEL=0\n")
        self.assertEqual(s["mode"], "lock")
        self.assertEqual(s["rotation"], 1)
        self.assertFalse(s["normal"])

    def test_set_rotation_uses_lock_form(self):
        t = FakeTransport()
        adb.set_rotation(t, 0)
        self.assertEqual(t.commands, ["wm user-rotation lock 0"])

    def test_set_rotation_rejects_nonsense(self):
        with self.assertRaises(ValueError):
            adb.set_rotation(FakeTransport(), 9)


class TestRotationCommand(unittest.TestCase):
    def setUp(self):
        self.config = make_config()
        self.t = FakeTransport()

    def _run(self, argv, states):
        out = io.StringIO()
        discovery = Discovery(
            route=Route(transport=self.t, serial="1.2.3.4:5555", via="local",
                        address="1.2.3.4:5555", props=WATCH_PROPS),
            attempts=[],
        )
        with mock.patch("watchman.cli.load_config", return_value=self.config), \
             mock.patch("watchman.cli.state_mod.load", return_value=state.default_state()), \
             mock.patch("watchman.cli.state_mod.save"), \
             mock.patch("watchman.cli._connect", return_value=discovery), \
             mock.patch("watchman.cli.adb.rotation_state", side_effect=states), \
             mock.patch("watchman.cli.adb.set_rotation",
                        return_value=util.Result(["shell"], 0, "")) as set_rotation, \
             contextlib.redirect_stdout(out):
            code = cli.main(argv)
        return code, out.getvalue(), set_rotation

    def test_reports_stuck_rotation_without_changing_it(self):
        code, out, set_rotation = self._run(["rotation"], [STUCK])
        self.assertEqual(code, 0)
        self.assertIn("STUCK sideways", out)
        self.assertIn("watchctl rotation --fix", out)
        set_rotation.assert_not_called()

    def test_fix_locks_zero_and_reads_it_back(self):
        code, out, set_rotation = self._run(["rotation", "--fix"], [STUCK, NORMAL])
        self.assertEqual(code, 0)
        self.assertIn("fixed", out)
        self.assertIn("normal", out)
        set_rotation.assert_called_once_with(self.t, 0)

    def test_fix_that_does_not_take_effect_fails(self):
        code, out, _ = self._run(["rotation", "--fix"], [STUCK, STUCK])
        self.assertEqual(code, cli.EXIT_FAIL)
        self.assertIn("STUCK sideways", out)

    def test_lock_sets_an_explicit_value(self):
        code, _, set_rotation = self._run(["rotation", "--lock", "1"], [STUCK, STUCK])
        self.assertEqual(code, 0)
        set_rotation.assert_called_once_with(self.t, 1)

    def test_json_has_before_after_and_changed(self):
        code, out, _ = self._run(["rotation", "--fix", "--json"], [STUCK, NORMAL])
        self.assertEqual(code, 0)
        data = json.loads(out)
        self.assertTrue(data["changed"])
        self.assertEqual(data["before"]["rotation"], 1)
        self.assertEqual(data["after"]["rotation"], 0)


if __name__ == "__main__":
    unittest.main()
