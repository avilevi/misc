import os
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

from watchman import projectreg
from tests.fakes import make_artifact, make_project


def git(cwd, *args):
    return subprocess.run(
        ["git", "-c", "user.name=Test", "-c", "user.email=test@example.com"] + list(args),
        cwd=cwd, capture_output=True, text=True,
    )


class TestGitIntelligence(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        git(self.root, "init", "-q")
        (self.root / "watch").mkdir()
        (self.root / "watch" / "Main.kt").write_text("v1\n")
        git(self.root, "add", ".")
        git(self.root, "commit", "-q", "-m", "first watch version")
        self.first = git(self.root, "rev-parse", "--short", "HEAD").stdout.strip()
        self.project = make_project(dir=str(self.root), watch_paths=["watch"])
        # The artifact was built after the first commit.
        time.sleep(0.02)
        self.artifact = make_artifact(self.project, mtime=time.time() + 5)

    def tearDown(self):
        self.tmp.cleanup()

    def test_clean_tree_and_fresh_artifact_is_current(self):
        b = projectreg.build_state(self.project, self.artifact)
        self.assertFalse(b["needs"], b)

    def test_dirty_watch_path_needs_a_build(self):
        (self.root / "watch" / "Main.kt").write_text("v2\n")
        b = projectreg.build_state(self.project, self.artifact)
        self.assertTrue(b["needs"])
        self.assertIn("uncommitted", b["reason"])

    def test_source_newer_than_artifact_needs_a_build(self):
        old = make_artifact(self.project, mtime=time.time() - 3600)
        time.sleep(0.02)
        (self.root / "watch" / "Main.kt").write_text("v3\n")
        b = projectreg.build_state(self.project, old)
        self.assertTrue(b["needs"])

    def test_changes_since_recorded_commit(self):
        (self.root / "watch" / "Main.kt").write_text("v2\n")
        git(self.root, "commit", "-qam", "second watch version")
        ch = projectreg.changes(self.project, {"commit": self.first})
        self.assertTrue(any("second watch version" in line for line in ch["commits"]))
        self.assertEqual(ch["baseline"], f"commit {self.first}")

    def test_changes_date_fallback(self):
        ch = projectreg.changes(self.project, {"lastUpdateTime": "2020-01-01 00:00:00"})
        self.assertTrue(ch["commits"])
        self.assertIn("no commit recorded", ch["baseline"])

    def test_no_baseline_says_so(self):
        ch = projectreg.changes(self.project, None)
        self.assertEqual(ch["baseline"], "no installed baseline")
        self.assertIn("install it once", ch["note"])

    def test_release_baseline_uses_publication_time(self):
        ch = projectreg.changes(self.project, {"release_published_at": "2026-11-11T16:00:00+00:00"})
        self.assertIn("release published", ch["baseline"])

    def test_release_artifact_reference_is_publication_time(self):
        art = make_artifact(self.project, mtime=time.time(), published_at=time.time() + 5)
        b = projectreg.build_state(self.project, art)
        self.assertFalse(b["needs"], b)


if __name__ == "__main__":
    unittest.main()
