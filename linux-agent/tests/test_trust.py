"""Starting in a new folder: trusting it from the app, and answering Claude's one-time questions with one tap each."""
import json
import unittest
from unittest import mock

from helpers import HOME, ROOT, Running, server

import chat

SECRET = "cd" * 32
CLAUDE_JSON = HOME / ".claude.json"


class TrustTest(unittest.TestCase):
    def setUp(self):
        self.saved = CLAUDE_JSON.read_text() if CLAUDE_JSON.exists() else None
        chat.set_in_app(ROOT / "other", False)
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)

    def tearDown(self):
        self.agent.close()
        if self.saved is None:
            CLAUDE_JSON.unlink(missing_ok=True)
        else:
            CLAUDE_JSON.write_text(self.saved)

    def post(self, path, body):
        return self.agent.signed("POST", path, body, secret=SECRET)

    def test_trust_is_a_feature(self):
        code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET)
        self.assertIn("trust", body["features"])

    def test_trusting_from_the_app_lets_a_chat_start_and_keeps_claudes_own_settings(self):
        other = str((ROOT / "other").resolve())
        CLAUDE_JSON.write_text(json.dumps({"numStartups": 7, "projects": {other: {"allowedTools": ["Read"]}}}))
        CLAUDE_JSON.chmod(0o600)
        code, body = self.post("/api/v1/chat/start", {"folder": "other"})
        self.assertEqual((409, "not_trusted"), (code, body["code"]))
        self.assertIn("Trust it from the app", body["error"])

        code, body = self.post("/api/v1/trust", {"folder": "other"})
        self.assertEqual(200, code, body)
        self.assertTrue(body["status"]["trusted"])
        data = json.loads(CLAUDE_JSON.read_text())
        self.assertEqual(7, data["numStartups"])
        self.assertEqual({"allowedTools": ["Read"], "hasTrustDialogAccepted": True}, data["projects"][other])
        self.assertEqual(0o600, CLAUDE_JSON.stat().st_mode & 0o777)
        self.assertEqual([], [p.name for p in HOME.glob(".claude.json.benchyard-*")])

        code, body = self.agent.signed("GET", "/api/v1/folders", secret=SECRET)
        self.assertTrue({f["name"]: f for f in body["folders"]}["other"]["trusted"])
        code, body = self.post("/api/v1/chat/start", {"folder": "other"})
        self.assertEqual(200, code, body)
        self.post("/api/v1/chat/delete", {"chat": body["chat"]["id"]})

    def test_trust_starts_claude_json_when_there_is_none_and_is_idempotent(self):
        CLAUDE_JSON.unlink(missing_ok=True)
        for _ in range(2):
            code, body = self.post("/api/v1/trust", {"folder": "other"})
            self.assertEqual(200, code, body)
        self.assertTrue(chat.trusted(ROOT / "other"))

    def test_trust_takes_only_listed_folders(self):
        for bad in ("../etc", "/etc", ".hidden", ".assistant", "nope", 5, None):
            code, body = self.post("/api/v1/trust", {"folder": bad})
            self.assertEqual((400, "unknown_folder"), (code, body["code"]), bad)

    def test_an_unreadable_claude_json_is_never_replaced(self):
        CLAUDE_JSON.write_text("{half written")
        with mock.patch.object(chat.time, "sleep"):
            code, body = self.post("/api/v1/trust", {"folder": "other"})
        self.assertEqual((500, "trust_failed"), (code, body["code"]))
        self.assertEqual("{half written", CLAUDE_JSON.read_text())

    def test_the_home_folder_is_never_trusted(self):
        self.assertFalse(chat.trust(HOME))


class AnswerTest(unittest.TestCase):
    """POST action key: waits for the answer's effect, and starts Remote Control again when a yes ended Claude."""

    def setUp(self):
        self.path = ROOT / "other"
        self.rc_calls = []
        self.sent = []
        patches = [
            mock.patch.object(server, "ANSWER_POLL_S", 0),
            mock.patch.object(server, "ANSWER_SETTLE_S", 5),
            mock.patch.object(server.subprocess, "run", side_effect=self.fake_screen),
            mock.patch.object(server, "rc", side_effect=self.fake_rc),
            mock.patch.object(server, "screen_text", side_effect=lambda p: self.screens[0]),
        ]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)

    def fake_screen(self, args, **kw):
        self.sent.append(args[-1])
        self.screens.pop(0) if len(self.screens) > 1 else None
        return mock.Mock(returncode=0, stdout="", stderr="")

    def fake_rc(self, *args, **kw):
        self.rc_calls.append(args[0])
        if args[0] == "check":
            return 0, self.health.pop(0) if len(self.health) > 1 else self.health[0]
        return 2, "started Remote Control; it's waiting for a one-time answer."

    def test_a_yes_that_ends_claude_starts_remote_control_again(self):
        # Trust menu answered, Claude printed "Remote Control did not start" and exited.
        self.screens = ["Do you trust the files in this folder?", ""]
        self.health = ["down"]
        code, out = server.answer(self.path, "1", "1\r")
        self.assertEqual(["1\r"], self.sent)
        self.assertEqual(["check", "start"], self.rc_calls)
        self.assertEqual(2, code)
        self.assertIn("starting Remote Control again", out)

    def test_any_choice_that_is_not_a_no_starts_it_again(self):
        # Which number is yes depends on the question: here the second choice.
        menu = "Remote Control\n  1. Cancel\n❯ 2. Yes, enable it\nEnter to confirm"
        for key, wire in (("2", "2\r"), ("enter", "\r")):
            self.screens = [menu, ""]
            self.health = ["down"]
            self.rc_calls.clear()
            server.answer(self.path, key, wire)
            self.assertIn("start", self.rc_calls, key)

    def test_reading_no_from_the_question(self):
        trust = "Do you trust the files in this folder?\n❯ 1. Yes, proceed\n  2. No, exit\nEnter to confirm"
        self.assertFalse(server.declined(trust, "1"))
        self.assertTrue(server.declined(trust, "2"))
        self.assertFalse(server.declined(trust, "enter"))
        self.assertTrue(server.declined(trust.replace("❯ 1", "  1").replace("  2. No", "❯ 2. No"), "enter"))
        self.assertTrue(server.declined("Enable Remote Control? (y/n)", "n"))
        self.assertFalse(server.declined("Enable Remote Control? (y/n)", "y"))
        self.assertFalse(server.declined("Enable Remote Control? (y/n)", "enter"))
        self.assertTrue(server.declined("Overwrite it? [y/N]", "enter"))
        self.assertFalse(server.declined("1. Yes\n2. Yes, and don't ask again for this folder", "2"))
        self.assertTrue(server.declined("1. Continue\n2. Don't continue", "2"))

    def test_a_no_leaves_it_stopped(self):
        self.screens = ["Do you trust the files in this folder?\n❯ 1. Yes, proceed\n  2. No, exit", ""]
        self.health = ["down"]
        for key in ("n", "2"):
            self.screens = ["Do you trust the files in this folder?\n❯ 1. Yes, proceed\n  2. No, exit", ""]
            self.rc_calls.clear()
            self.assertEqual(0, server.answer(self.path, key, key + "\r")[0])
            self.assertNotIn("start", self.rc_calls)

    def test_it_waits_for_the_next_question(self):
        self.screens = ["Do you trust the files in this folder?", "Enable Remote Control? (y/n)"]
        # The old question is still on screen for a moment, then the next one.
        self.health = ["waiting", "waiting"]
        real = self.screens
        seen = iter(["Do you trust the files in this folder?", "Enable Remote Control? (y/n)"])
        with mock.patch.object(server, "screen_text", side_effect=lambda p: next(seen, real[-1])):
            code, _ = server.answer(self.path, "enter", "\r")
        self.assertEqual(0, code)
        self.assertEqual(["check"], self.rc_calls)

    def test_it_waits_for_remote_control_to_connect(self):
        self.screens = ["Enable Remote Control? (y/n)", ""]
        self.health = ["disconnected", "disconnected", "ok"]
        self.assertEqual(0, server.answer(self.path, "y", "y\r")[0])
        self.assertEqual(["check", "check", "check"], self.rc_calls)

    def test_a_folder_in_the_older_in_app_mode_is_not_restarted(self):
        self.screens = ["?", ""]
        self.health = ["down"]
        chat.set_in_app(self.path, True)
        try:
            server.answer(self.path, "y", "y\r")
        finally:
            chat.set_in_app(self.path, False)
        self.assertNotIn("start", self.rc_calls)


if __name__ == "__main__":
    unittest.main()
