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

    def test_both_command_names_work_through_their_links(self):
        # install.sh links ~/.local/bin/benchyard-agent and ~/.local/bin/claude-rc to the same script.
        for name in ("benchyard-agent", "claude-rc"):
            link = self.home / "bin" / name
            link.symlink_to(AGENT / "claude-rc.sh")
            r = subprocess.run([str(link), "version"], capture_output=True, text=True, env=self.env, timeout=30)
            self.assertEqual((0, (AGENT / "VERSION").read_text()), (r.returncode, r.stdout), name)
            r = subprocess.run([str(link), "autostart", "on", str(self.home / "nope")], capture_output=True,
                               text=True, env=self.env, timeout=30)
            self.assertIn("No such folder", r.stdout + r.stderr)
            self.assertIn("benchyard-agent:", r.stdout + r.stderr, "messages use the new name under both")

    def test_activate_links_both_commands_and_names_the_units_after_the_product(self):
        # A stub systemctl stands in for the user manager; the unit names must not change (self-update relies on them).
        bin_dir = self.home / "bin"
        (bin_dir / "systemctl").write_text("#!/bin/sh\nexit 0\n")
        (bin_dir / "systemctl").chmod(0o755)
        (bin_dir / "sleep").write_text("#!/bin/sh\nexit 0\n")
        (bin_dir / "sleep").chmod(0o755)
        base = self.home / "data" / "claude-control"
        (base / "1.0.0").mkdir(parents=True)
        (base / "1.0.0" / "VERSION").write_text("1.0.0\n")
        (base / "current").symlink_to("1.0.0")
        env = {**self.env, "CLAUDE_CONTROL_HOME": str(base)}
        r = subprocess.run(["bash", str(AGENT / "install.sh"), "--activate"], capture_output=True, text=True,
                           env=env, timeout=60)
        self.assertEqual(0, r.returncode, r.stdout + r.stderr)
        target = str(base / "current" / "claude-rc.sh")
        for name in ("benchyard-agent", "claude-rc"):
            self.assertEqual(target, os.readlink(self.home / ".local" / "bin" / name))
        units = self.home / ".config" / "systemd" / "user"
        web = (units / "claude-rc-web.service").read_text()
        self.assertIn("Description=Benchyard Agent:", web)
        self.assertIn("Description=Benchyard Agent:", (units / "claude-rc-autostart.service").read_text())
        self.assertNotIn("DellServerTools", web)

    def test_start_refuses_a_folder_in_in_app_mode(self):
        cfg = self.home / ".config" / "claude-rc"
        cfg.mkdir(parents=True)
        (cfg / "in-app").write_text(f"{self.project.resolve()}\n")
        code, out = self.rc("start", str(self.project))
        self.assertEqual(4, code, out)
        self.assertIn("in-app mode", out)

    def held(self):
        script = ('source <(sed -n "/^newest_held_by_chat()/,/^}/p;/^held_by_chat()/,/^}/p" "$1"); STATE_DIR="$2"; '
                  'newest_held_by_chat "$3"')
        return subprocess.run(["bash", "-c", script, "x", str(AGENT / "claude-rc.sh"),
                               str(Path(self.env["XDG_CACHE_HOME"], "claude-rc")), str(self.project)],
                              env=self.env, capture_output=True, text=True).returncode == 0

    def test_remote_control_starts_fresh_when_an_in_app_chat_holds_the_newest_conversation(self):
        import re
        proj = Path(self.env["HOME"], ".claude", "projects") / re.sub(r"[^A-Za-z0-9]", "-", str(self.project))
        proj.mkdir(parents=True)
        self.assertFalse(self.held())
        old, new = "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222"
        (proj / f"{old}.jsonl").write_text("{}\n")
        os.utime(proj / f"{old}.jsonl", (1, 1))
        (proj / f"{new}.jsonl").write_text("{}\n")
        chat = Path(self.env["XDG_CACHE_HOME"], "claude-rc", "chats", "0123456789abcdef")
        chat.mkdir(parents=True)
        (chat / "meta.json").write_text(f'{{\n "id": "0123456789abcdef",\n "sessionId": "{old}"\n}}')
        self.assertFalse(self.held())  # the chat holds an older one: --continue is fine
        (chat / "meta.json").write_text(f'{{\n "id": "0123456789abcdef",\n "sessionId": "{new}"\n}}')
        self.assertTrue(self.held())
        (chat / "released").touch()  # moved to Remote Control: no longer the chat's
        self.assertFalse(self.held())

    def test_remote_control_starts_fresh_when_the_newest_conversation_is_archived(self):
        import re
        proj = Path(self.env["HOME"], ".claude", "projects") / re.sub(r"[^A-Za-z0-9]", "-", str(self.project))
        proj.mkdir(parents=True)
        cfg = self.home / ".config" / "claude-rc"
        cfg.mkdir(parents=True)
        script = ('source <(sed -n "/^ARCHIVED_FILE=/p;/^newest_archived()/,/^}/p;/^archived()/p" "$1"); '
                  'newest_archived "$2"')

        def archived():
            return subprocess.run(["bash", "-c", script, "x", str(AGENT / "claude-rc.sh"), str(self.project)],
                                  env=self.env, capture_output=True, text=True).returncode == 0

        self.assertFalse(archived())  # no conversation, no archive file
        old, new = "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222"
        (proj / f"{old}.jsonl").write_text("{}\n")
        os.utime(proj / f"{old}.jsonl", (1, 1))
        (proj / f"{new}.jsonl").write_text("{}\n")
        (cfg / "archived-sessions").write_text(f"{old}\n")
        self.assertFalse(archived())  # an older one is archived: --continue picks the newest, which isn't
        (cfg / "archived-sessions").write_text(f"{old}\n{new}\n")
        self.assertTrue(archived())

    def test_a_conversation_the_claude_app_ended_is_not_resumed(self):
        import json
        import re
        proj = Path(self.env["HOME"], ".claude", "projects") / re.sub(r"[^A-Za-z0-9]", "-", str(self.project))
        proj.mkdir(parents=True)
        sid = "11111111-1111-4111-8111-111111111111"
        script = 'source <(sed -n "/^ended_elsewhere()/,/^}/p" "$1"); ended_elsewhere "$2" "$3"'

        def ended():
            return subprocess.run(["bash", "-c", script, "x", str(AGENT / "claude-rc.sh"), str(self.project), sid],
                                  env=self.env, capture_output=True, text=True).returncode == 0

        self.assertFalse(ended())  # no transcript
        user = json.dumps({"type": "user", "message": {"role": "user", "content": "hi"}}, separators=(",", ":"))
        gone = json.dumps({"type": "system", "subtype": "informational", "isMeta": False, "content":
                           "Remote Control disconnected — this session was ended or archived (code 4090)"},
                          separators=(",", ":"))
        (proj / f"{sid}.jsonl").write_text(user + "\n")
        self.assertFalse(ended())
        (proj / f"{sid}.jsonl").write_text(user + "\n" + gone + "\n")
        self.assertTrue(ended())
        (proj / f"{sid}.jsonl").write_text(user + "\n" + gone + "\n" + user + "\n")
        self.assertFalse(ended())  # used again after it was unarchived

    def test_unknown_command(self):
        code, out = self.rc("frobnicate")
        self.assertNotEqual(0, code)
        self.assertIn("unknown command", out)


if __name__ == "__main__":
    unittest.main()
