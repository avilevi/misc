import types
import unittest
from unittest import mock

from watchman import routes, state, util
from tests.fakes import make_config


def transport(serial):
    return types.SimpleNamespace(serial=serial, describe=lambda: f"fake {serial}")


WATCH_PROPS = {"model": "SM-L705F", "characteristics": "nosdcard,watch", "serialno": "X"}
PHONE_PROPS = {"model": "SM-S918B", "characteristics": "default", "serialno": "P"}


class TestDiscovery(unittest.TestCase):
    def setUp(self):
        self.config = make_config()
        self.watch = self.config.watches[0]
        self.data = state.default_state()

    def _patch(self, *, phone_ok=False, local_devices=None, phone_devices=None,
               local_mdns=None, phone_mdns=None, identify=None):
        probe = util.Result(["ssh"], 0 if phone_ok else 255, "",
                            "" if phone_ok else "Connection refused")
        return [
            mock.patch("watchman.routes.phone_ssh_probe", return_value=probe),
            mock.patch("watchman.routes.adb.adb_devices", side_effect=lambda phone=None: (
                (local_devices or []) if phone is None else (phone_devices or []))),
            mock.patch("watchman.routes.adb.adb_mdns", side_effect=lambda phone=None: (
                (local_mdns or []) if phone is None else (phone_mdns or []))),
            mock.patch("watchman.routes.adb.adb_connect", return_value=util.Result(["connect"], 0, "connected")),
            mock.patch("watchman.routes.adb.make_transport", side_effect=lambda serial, phone=None: transport(serial)),
            mock.patch("watchman.routes.adb.identify", side_effect=identify or self._identify),
        ]

    def _identify(self, t):
        return WATCH_PROPS if t.serial != "phone" else PHONE_PROPS

    def test_watch_already_on_local_adb(self):
        patches = self._patch(local_devices=[{"serial": "192.168.31.236:46241", "state": "device"}])
        for p in patches:
            p.start()
        try:
            d = routes.discover(self.config, self.watch, self.data)
        finally:
            for p in patches:
                p.stop()
        self.assertIsNotNone(d.route)
        self.assertEqual(d.route.via, "local")
        self.assertEqual(d.route.serial, "192.168.31.236:46241")
        self.assertEqual(self.data["watches"]["watch"]["last_route"], "local")

    def test_phone_mdns_finds_the_rotating_port(self):
        patches = self._patch(
            phone_ok=True,
            local_devices=[{"serial": "phone", "state": "device"}],
            phone_mdns=["192.168.31.236:41235"],
        )
        for p in patches:
            p.start()
        try:
            d = routes.discover(self.config, self.watch, self.data)
        finally:
            for p in patches:
                p.stop()
        self.assertIsNotNone(d.route)
        self.assertEqual(d.route.via, "phone-ssh")
        self.assertEqual(d.route.serial, "192.168.31.236:41235")

    def test_phone_down_and_no_watch_explains_termux(self):
        patches = self._patch(phone_ok=False)
        for p in patches:
            p.start()
        try:
            d = routes.discover(self.config, self.watch, self.data)
        finally:
            for p in patches:
                p.stop()
        self.assertIsNone(d.route)
        self.assertIn("sshd", d.hint)

    def test_a_different_watch_is_not_claimed(self):
        def ident(t):
            return {"model": "OTHER-WATCH", "characteristics": "watch"} if t.serial == "w2" else WATCH_PROPS
        patches = self._patch(local_devices=[{"serial": "w2", "state": "device"}], identify=ident)
        for p in patches:
            p.start()
        try:
            d = routes.discover(self.config, self.watch, self.data)
        finally:
            for p in patches:
                p.stop()
        self.assertIsNone(d.route)
        self.assertTrue(any("not SM-L705F" in a.detail for a in d.attempts))

    def test_learned_address_is_tried_from_the_phone(self):
        state.remember_address(self.data, self.watch.id, "10.25.3.7:4321", "phone-ssh")
        patches = self._patch(phone_ok=True)
        for p in patches:
            p.start()
        try:
            d = routes.discover(self.config, self.watch, self.data)
        finally:
            for p in patches:
                p.stop()
        self.assertIsNotNone(d.route)
        self.assertEqual(d.route.serial, "10.25.3.7:4321")

    def test_explicit_address_wins(self):
        patches = self._patch(phone_ok=True)
        for p in patches:
            p.start()
        try:
            d = routes.discover(self.config, self.watch, self.data, address="1.2.3.4:5555")
        finally:
            for p in patches:
                p.stop()
        self.assertEqual(d.route.serial, "1.2.3.4:5555")


if __name__ == "__main__":
    unittest.main()
