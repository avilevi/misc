import unittest

from watchman import config as config_mod


class TestRegistry(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.config = config_mod.load_config()

    def test_watch_projects(self):
        self.assertEqual(
            {p.id for p in self.config.projects},
            {"parking", "wrist", "warden", "familylink", "hc",
             "personal-assistant", "settings-sync", "findmykids"},
        )

    def test_packages_are_unique(self):
        packages = [p.package for p in self.config.projects]
        self.assertEqual(len(packages), len(set(packages)))

    def test_every_project_has_an_activity_and_apk_path(self):
        for p in self.config.projects:
            self.assertTrue(p.activity.endswith("MainActivity"), p.activity)
            self.assertTrue(p.apk_paths)
            self.assertTrue(p.watch_paths)

    def test_project_dirs_exist(self):
        for p in self.config.projects:
            self.assertTrue(p.root.is_dir(), p.root)

    def test_version_modes(self):
        modes = {p.id: p.version_mode for p in self.config.projects}
        self.assertEqual(modes["parking"], "hash")
        self.assertEqual(modes["wrist"], "hash")
        self.assertEqual(modes["warden"], "versioncode")
        self.assertEqual(modes["familylink"], "versioncode")
        self.assertEqual(modes["hc"], "versioncode")
        self.assertEqual(modes["personal-assistant"], "versioncode")

    def test_debug_builds_are_not_installed(self):
        # Release APKs only: a project may only point at a debug build when it
        # explicitly opts in, and wrist-terminal (which has no release
        # variant) is the only one that does.
        for project in self.config.projects:
            if project.allow_debug:
                self.assertEqual(project.id, "wrist")
                continue
            for path in project.apk_paths:
                self.assertNotIn("/debug/", path, project.id)

    def test_hc_has_no_debug_variant(self):
        packages = {p.package for p in self.config.projects}
        self.assertIn("com.hcexport", packages)
        self.assertNotIn("com.hcexport.debug", packages)

    def test_hc_comes_from_the_local_publish_dir(self):
        hc = self.config.project("hc")
        self.assertEqual(hc.desired, "local")
        self.assertIsNone(hc.release)
        self.assertTrue(hc.apk_paths[0].endswith("downloads/hc-sync/wear-release.apk"), hc.apk_paths)
        self.assertTrue(hc.phone_apk.endswith("downloads/hc-sync/app-release.apk"), hc.phone_apk)
        self.assertTrue(hc.apk_candidates()[0].is_file(), hc.apk_paths)
        self.assertTrue(hc.phone_apk_path().is_file(), hc.phone_apk)

    def test_data_layer_projects_declare_the_phone_apk(self):
        for pid in ("parking", "wrist", "warden", "familylink", "hc"):
            p = self.config.project(pid)
            self.assertTrue(p.same_signing_as_phone, pid)
            self.assertIsNotNone(p.phone_apk, pid)
            self.assertEqual(p.phone_package, p.package)

    def test_watch_matching_uses_characteristics_substring(self):
        w = self.config.watches[0]
        self.assertTrue(config_mod.watch_matches(
            w, {"model": "Pixel Watch 5", "characteristics": "nosdcard,watch"}))
        self.assertFalse(config_mod.watch_matches(
            w, {"model": "SM-S918B", "characteristics": "default"}))
        self.assertFalse(config_mod.watch_matches(
            w, {"model": "Galaxy Watch Ultra", "characteristics": "nosdcard,watch"}))

    def test_watch_selection(self):
        self.assertEqual(self.config.watch(None).id, "pixel-watch-5")
        self.assertEqual(self.config.watch("Pixel Watch 5").id, "pixel-watch-5")


if __name__ == "__main__":
    unittest.main()
