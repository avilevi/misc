import unittest
from unittest import mock

from watchman import adb, util
from watchman.config import PhoneConfig
from watchman.transport import LocalTransport, PhoneTransport, ssh_options


class TestPhoneTransport(unittest.TestCase):
    def setUp(self):
        self.phone = PhoneConfig(label="Phone", tailscale_ip="100.0.0.1", ssh_port=8022,
                                 ssh_user="u0_a1", adb="adb")
        self.t = PhoneTransport(self.phone, "10.0.0.5:4444")

    def test_shell_runs_adb_on_the_phone_with_quoting(self):
        with mock.patch("watchman.transport.util.run",
                        return_value=util.Result([], 0, "ok")) as run:
            self.t.shell("getprop ro.product.model")
        argv = run.call_args[0][0]
        self.assertEqual(argv[0], "ssh")
        self.assertIn("u0_a1@100.0.0.1", argv)
        self.assertIn("adb -s 10.0.0.5:4444 shell 'getprop ro.product.model'", argv[-1])

    def test_screencap_uses_exec_out(self):
        with mock.patch("watchman.transport.util.run_bytes",
                        return_value=util.Result([], 0, stdout_bytes=b"x")) as run:
            self.t.screencap()
        argv = run.call_args[0][0]
        self.assertIn("adb -s 10.0.0.5:4444 exec-out screencap -p", argv[-1])

    def test_multiplexing_is_on_by_default(self):
        opts = ssh_options(self.phone)
        self.assertIn("ControlMaster=auto", opts)
        self.assertTrue(any(o.startswith("ControlPath=") for o in opts))

    def test_make_transport_with_a_phone_is_a_phone_transport(self):
        self.assertIsInstance(adb.make_transport("10.0.0.5:4444", phone=self.phone),
                              PhoneTransport)

    def test_make_transport_without_a_phone_is_local(self):
        self.assertIsInstance(adb.make_transport("10.0.0.5:4444"), LocalTransport)

    def test_local_transport_uses_absolute_adb(self):
        t = LocalTransport("10.0.0.5:4444")
        with mock.patch("watchman.androidtools.adb_path", return_value="/usr/bin/adb"):
            with mock.patch("watchman.transport.util.run",
                            return_value=util.Result([], 0, "ok")) as run:
                t.shell("true")
        argv = run.call_args[0][0]
        self.assertEqual(argv[0], "/usr/bin/adb")


class TestRunBytes(unittest.TestCase):
    def test_success_keeps_stdout_bytes_and_decodes_stderr(self):
        # Regression: screencap crashed with "multiple values for argument
        # 'stderr'" because run_bytes passed stderr twice on the success path.
        completed = mock.Mock(returncode=0, stdout=b"\x89PNG\r\n", stderr=b"warn")
        with mock.patch("watchman.util.subprocess.run", return_value=completed):
            r = util.run_bytes(["adb"], timeout=5)
        self.assertTrue(r.ok)
        self.assertEqual(r.stdout_bytes, b"\x89PNG\r\n")
        self.assertEqual(r.stdout, "")
        self.assertEqual(r.stderr, "warn")

if __name__ == "__main__":
    unittest.main()
