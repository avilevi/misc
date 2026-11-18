import json
import os
import tempfile
import unittest
from pathlib import Path

from watchman import state


class TestState(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        os.environ["WATCH_MANAGER_STATE_DIR"] = self.tmp.name
        self.data = state.default_state()

    def tearDown(self):
        os.environ.pop("WATCH_MANAGER_STATE_DIR", None)
        self.tmp.cleanup()

    def test_round_trip(self):
        state.ensure_watch(self.data, "watch-ultra", "Galaxy Watch Ultra", "SM-L705F")
        state.set_app(self.data, "watch-ultra", "com.warden", {"versionCode": 7})
        state.save(self.data)
        loaded = state.load()
        self.assertEqual(loaded["watches"]["watch-ultra"]["label"], "Galaxy Watch Ultra")
        self.assertEqual(state.get_app(loaded, "watch-ultra", "com.warden")["versionCode"], 7)

    def test_corrupt_state_is_banked(self):
        p = Path(self.tmp.name) / "state.json"
        p.write_text("{not json")
        loaded = state.load()
        self.assertEqual(loaded["schema"], state.SCHEMA)
        self.assertTrue((Path(self.tmp.name) / "state.json.corrupt").exists())

    def test_pending_preserves_since(self):
        state.set_pending(self.data, "w", "pkg", {"project": "x", "since": "2026-01-01T00:00:00+00:00"})
        state.set_pending(self.data, "w", "pkg", {"project": "x"})
        self.assertEqual(state.pending_for(self.data)[0]["since"], "2026-01-01T00:00:00+00:00")

    def test_clear_pending(self):
        state.set_pending(self.data, "w", "pkg", {"project": "x"})
        state.set_pending(self.data, "w", "pkg", None)
        self.assertEqual(state.pending_for(self.data), [])
        self.assertNotIn("w", self.data["pending"])

    def test_addresses_are_capped(self):
        for i in range(30):
            state.remember_address(self.data, "w", f"10.0.0.{i}:5555", "local")
        ws = state.watch_state(self.data, "w")
        self.assertEqual(len(ws["addresses"]), 20)

    def test_address_without_port_is_not_a_route(self):
        state.remember_address(self.data, "w", "192.168.31.236", "local")
        self.assertEqual(state.watch_state(self.data, "w")["addresses"], [])

    def test_record_seen_keeps_the_configured_label(self):
        state.ensure_watch(self.data, "w", "Galaxy Watch Ultra", "SM-L705F")
        state.record_seen(self.data, "w", route="local", serial="s", address=None,
                          props={"model": "SM-L705F", "characteristics": "nosdcard,watch"})
        self.assertEqual(self.data["watches"]["w"]["label"], "Galaxy Watch Ultra")
        self.assertEqual(self.data["watches"]["w"]["model"], "SM-L705F")

    def test_record_seen(self):
        state.record_seen(self.data, "w", route="phone-ssh", serial="1.2.3.4:5555",
                          address="1.2.3.4:5555",
                          props={"model": "SM-L705F", "characteristics": "nosdcard,watch"})
        ws = self.data["watches"]["w"]
        self.assertEqual(ws["last_route"], "phone-ssh")
        self.assertEqual(ws["last_seen"][:4], "2026")  # ISO date, not proof of *which* day
        self.assertEqual(ws["addresses"][0]["address"], "1.2.3.4:5555")

    def test_saved_file_is_private(self):
        state.save(self.data)
        mode = oct(os.stat(Path(self.tmp.name) / "state.json").st_mode & 0o777)
        self.assertEqual(mode, "0o600")


if __name__ == "__main__":
    unittest.main()
