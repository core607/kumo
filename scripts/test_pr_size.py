"""Exercise the public size checker in disposable Git repositories."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().with_name("check_pr_size.py")


class SizeTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.env = os.environ.copy()
        for key in subprocess.check_output(["git", "rev-parse", "--local-env-vars"], text=True).split():
            self.env.pop(key, None)
        self.git("init", "-q", "-b", "main")
        self.git("config", "core.autocrlf", "false")
        self.git("config", "core.hooksPath", str(self.root / ".git" / "no-hooks"))
        for key, default in (("user.name", "CI"), ("user.email", "ci@example.invalid")):
            if not self.git("config", "--get", "--default", "", key).strip():
                self.git("config", key, default)
        self.commit()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, env=self.env)

    def commit(self):
        self.git("add", "-A")
        self.git("-c", "commit.gpgSign=false", "commit", "-q", "--allow-empty",
                 "-m", "test: record size fixture",
                 "-m", "Co-authored-by: Hiyori <noreply@openai.com>")

    def check(self, *args, expected=0):
        run = subprocess.run([sys.executable, SCRIPT, *args], cwd=self.root, env=self.env,
                             text=True, capture_output=True)
        self.assertEqual(run.returncode, expected, run.stderr + run.stdout)
        return run.stdout

    def test_branch_and_index(self):
        self.git("switch", "-q", "-c", "topic")
        file = self.root / "work"
        for count in (500, 501, 1000):
            file.write_bytes(b"x\n" * count)
            self.commit()
            result = self.check("main")
            self.assertIn(f"{count} review lines", result)
            self.assertEqual("::warning::" in result, count > 500)
        self.git("switch", "-q", "main")
        (self.root / "base-only").write_bytes(b"y\n" * 900)
        self.commit()
        self.assertIn("1000 review lines", self.check("main", "topic"))
        self.git("switch", "-q", "topic")
        file.write_bytes(b"x\n" * 1001)
        self.git("add", "work")
        file.write_bytes(b"unstaged\n")
        self.assertIn("1001 review lines", self.check("main", "--cached", expected=1))

    def test_files_and_lockfiles(self):
        for i in range(25):
            (self.root / str(i)).write_bytes(b"\x00" * 64)
        self.git("add", "-A")
        self.assertEqual("0 review lines across 25 files\n", self.check("HEAD", "--cached"))
        (self.root / "app").mkdir()
        (self.root / "app/package-lock.json").write_bytes(b"lock\n" * 1200)
        self.commit()
        self.assertIn("::warning::0 review lines across 26 files", self.check("HEAD^"))

    def test_delete_edit_and_rename(self):
        legacy = self.root / "legacy"
        legacy.write_bytes(b"old\n" * 1200)
        before = self.root / "before"
        before.write_bytes(b"keep\n" * 100)
        (self.root / "edit").write_bytes(b"first\n")
        self.commit()
        legacy.unlink()
        after = self.root / ("odd\tname\n" if os.name != "nt" else "odd name")
        before.rename(after)
        after.write_bytes(b"keep\n" * 101)
        (self.root / "edit").write_bytes(b"second\n")
        self.commit()
        self.assertIn("4 review lines across 3 files", self.check("HEAD^"))

    def test_bad_base(self):
        self.check("missing", expected=2)


if __name__ == "__main__":
    unittest.main()
