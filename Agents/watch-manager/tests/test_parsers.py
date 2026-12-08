import unittest

from watchman import adb, androidtools


class TestDeviceParsing(unittest.TestCase):
    def test_devices_ignores_noise(self):
        text = """List of devices attached
* daemon not running; starting now at tcp:5037
* daemon started successfully
100.74.154.110:42377\tdevice product:dm3qxxx model:SM_S918B
192.168.31.236:46241\toffline
emulator-5554\tunauthorized
"""
        rows = adb.parse_devices(text)
        self.assertEqual(rows, [
            {"serial": "100.74.154.110:42377", "state": "device"},
            {"serial": "192.168.31.236:46241", "state": "offline"},
            {"serial": "emulator-5554", "state": "unauthorized"},
        ])

    def test_mdns_only_connect_targets(self):
        text = """List of discovered mdns services
adb-2A3B._adb-tls-connect._tcp.    192.168.31.236:41235
adb-2A3B._adb-tls-pairing._tcp.    192.168.31.236:37411
adb-9999._adb-tls-connect._tcp.    10.0.0.5:5555
"""
        self.assertEqual(adb.parse_mdns(text), [
            "192.168.31.236:41235",
            "10.0.0.5:5555",
        ])

    def test_props_and_watch_characteristics(self):
        text = "ro.product.model=SM-L705F\nro.build.characteristics=nosdcard,watch\n"
        props = adb.parse_props(text)
        self.assertEqual(props["ro.product.model"], "SM-L705F")
        self.assertTrue(adb.is_watch({"characteristics": "nosdcard,watch"}))
        self.assertFalse(adb.is_watch({"characteristics": "default"}))

    def test_package_info_present(self):
        text = """Packages:
  Package [com.warden] (abc):
    userId=10123
    pkg=Package{xyz}
    timeStamp=2026-11-09 17:15:00
    firstInstallTime=2026-11-09 17:15:00
    lastUpdateTime=2026-11-09 17:15:00
    versionCode=7 minSdk=34 targetSdk=36
    versionName=1.7
"""
        info = adb.parse_package_info(text, "com.warden")
        self.assertEqual(info["versionCode"], 7)
        self.assertEqual(info["versionName"], "1.7")
        self.assertEqual(info["lastUpdateTime"], "2026-11-09 17:15:00")

    def test_package_info_absent(self):
        self.assertIsNone(adb.parse_package_info("Unable to find package: com.foo", "com.foo"))
        self.assertIsNone(adb.parse_package_info("", "com.foo"))

    def test_package_list(self):
        text = "package:com.foo\npackage:com.bar\npackage:com.foo\n"
        self.assertEqual(adb.parse_package_list(text), ["com.bar", "com.foo"])

    def test_battery(self):
        text = """Current Battery Service state:
  AC powered: false
  USB powered: true
  Wireless powered: false
  status: 2
  level: 82
"""
        b = adb.parse_battery(text)
        self.assertEqual(b["level"], 82)
        self.assertTrue(b["charging"])
        self.assertFalse(b["full"])

    def test_ip_addresses(self):
        text = """1: lo    inet 127.0.0.1/8 scope host lo
2: wlan0    inet 192.168.31.236/24 brd 192.168.31.255 scope global wlan0
3: rmnet0    inet 10.25.3.7/24 scope global rmnet0
"""
        nets = adb.parse_ip_addresses(text)
        self.assertEqual([n["ip"] for n in nets], ["192.168.31.236", "10.25.3.7"])
        self.assertEqual(nets[0]["iface"], "wlan0")

    def test_screen_timeout_and_storage(self):
        self.assertEqual(adb.parse_screen_timeout("60000\n"), 60000)
        self.assertIsNone(adb.parse_screen_timeout("null\n"))
        self.assertEqual(
            adb.parse_free_space("Filesystem 1K-blocks Used Available Use% Mounted\n"
                                 "/dev/block/dm-4 1000000 400000 600000 40% /data\n"),
            600000,
        )


class TestApkParsing(unittest.TestCase):
    def test_badging(self):
        text = ("package: name='com.warden' versionCode='7' versionName='1.7' "
                "platformBuildVersionName='16'\nminSdkVersion:'34'\n")
        info = androidtools.parse_badging(text)
        self.assertEqual(
            info,
            {"package": "com.warden", "versionCode": 7, "versionName": "1.7",
             "debuggable": False},
        )

    def test_badging_flags_a_debug_build(self):
        text = ("package: name='com.hcexport.debug' versionCode='1' versionName='1.1'\n"
                "application-debuggable\n")
        self.assertTrue(androidtools.parse_badging(text)["debuggable"])
        release = ("package: name='com.hcexport' versionCode='108' versionName='1.108'\n")
        self.assertFalse(androidtools.parse_badging(release)["debuggable"])

    def test_no_badging(self):
        self.assertEqual(androidtools.parse_badging("nonsense"), {})

    def test_certs(self):
        text = """Signer #1 certificate DN: CN=Android Debug
Signer #1 certificate SHA-256 digest: 9c6fb6b4aa
Signer #2 certificate SHA-256 digest: 11223344bb
"""
        self.assertEqual(androidtools.parse_certs(text), ["11223344bb", "9c6fb6b4aa"])

    def test_certs_match_unknown(self):
        self.assertIsNone(androidtools.certs_match(None, None))


if __name__ == "__main__":
    unittest.main()
