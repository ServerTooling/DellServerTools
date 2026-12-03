"""claude-rc.sh: syntax of every shell script, and a smoke test of the commands that need no Claude."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from helpers import AGENT


class ShellTest(unittest.TestCase):
    def setUp(self):
        self.home = Path(tempfile.mkdtemp())
        bin_dir = self.home / "bin"
        bin_dir.mkdir()
        # claude-rc refuses to run without GNU screen; a stub is enough for these commands.
        (bin_dir / "screen").write_text("#!/bin/sh\nexit 1\n")
        (bin_dir / "screen").chmod(0o755)
        self.project = self.home / "repos" / "myproject"
        self.project.mkdir(parents=True)
        self.env = {**os.environ, "HOME": str(self.home), "PATH": f"{bin_dir}:{os.environ['PATH']}",
                    "XDG_CONFIG_HOME": str(self.home / ".config"), "XDG_CACHE_HOME": str(self.home / ".cache")}

    def rc(self, *args):
        r = subprocess.run(["bash", str(AGENT / "claude-rc.sh"), *args], capture_output=True, text=True,
                           env=self.env, timeout=30)
        return r.returncode, r.stdout + r.stderr

    def test_bash_syntax(self):
        for script in ("claude-rc.sh", "install.sh", "build-release.sh"):
            r = subprocess.run(["bash", "-n", str(AGENT / script)], capture_output=True, text=True)
            self.assertEqual(0, r.returncode, f"{script}: {r.stderr}")

    def test_autostart_on_status_list_off(self):
        self.assertEqual((0, "off\n"), self.rc("autostart", "status", str(self.project)))
        code, out = self.rc("autostart", "on", str(self.project))
        self.assertEqual(0, code, out)
        self.assertIn("will start at boot", out)
        code, out = self.rc("autostart", "on", str(self.project))
        self.assertIn("already starts at boot", out)
        self.assertEqual((0, "on\n"), self.rc("autostart", "status", str(self.project)))
        self.assertEqual((0, f"{self.project}\n"), self.rc("autostart", "list"))
        lines = (self.home / ".config" / "claude-rc" / "autostart").read_text().splitlines()
        self.assertEqual([str(self.project)], lines)
        code, out = self.rc("autostart", "off", str(self.project))
        self.assertIn("won't start at boot", out)
        self.assertEqual((0, ""), self.rc("autostart", "list"))

    def test_autostart_rejects_a_missing_folder(self):
        code, out = self.rc("autostart", "on", str(self.home / "nope"))
        self.assertNotEqual(0, code)
        self.assertIn("No such folder", out)

    def test_version_pair_and_devices(self):
        code, out = self.rc("version")
        self.assertEqual((0, (AGENT / "VERSION").read_text()), (code, out))
        code, out = self.rc("pair")
        self.assertEqual(0, code, out)
        self.assertRegex(out, r"Pairing code: \d{6}")
        code, out = self.rc("devices", "list")
        self.assertIn("No paired devices", out)
        code, out = self.rc("devices", "revoke", "Nope")
        self.assertNotEqual(0, code)

    def test_start_refuses_a_folder_in_in_app_mode(self):
        cfg = self.home / ".config" / "claude-rc"
        cfg.mkdir(parents=True)
        (cfg / "in-app").write_text(f"{self.project.resolve()}\n")
        code, out = self.rc("start", str(self.project))
        self.assertEqual(4, code, out)
        self.assertIn("in-app mode", out)

    def test_unknown_command(self):
        code, out = self.rc("frobnicate")
        self.assertNotEqual(0, code)
        self.assertIn("unknown command", out)


if __name__ == "__main__":
    unittest.main()
