"""The Home assistant and quick questions: folder setup, connections.json, and both chats end to end (fake Claude)."""
import json
import os
import shutil
import stat
import subprocess
import sys
import time
import unittest
from pathlib import Path
from unittest import mock

from helpers import AGENT, HOME, TMP
from test_chat import ChatTest as _ChatTest
from test_chat import fake_log

import assistant
import chat
import memory

ChatTest = _ChatTest
del _ChatTest
TOKEN = "tok-SECRET-123"
BAD = {"command": "no-such-mcp-command", "args": ["--key", TOKEN], "env": {"API_TOKEN": TOKEN}}
GOOD = {"command": "true", "args": [TOKEN]}
REMOTE = {"type": "http", "url": f"https://mcp.example.org/{TOKEN}", "headers": {"Authorization": f"Bearer {TOKEN}"}}


def reset():
    shutil.rmtree(assistant.folder(), ignore_errors=True)
    shutil.rmtree(memory.root(), ignore_errors=True)
    assistant.MARKER.unlink(missing_ok=True)


def write_connections(servers, raw=None):
    p = assistant.folder() / "connections.json"
    p.write_text(raw if raw is not None else json.dumps({"//": "note", "mcpServers": servers}))
    return p


def mode(p):
    return stat.S_IMODE(p.stat().st_mode)


class SetupTest(unittest.TestCase):
    def setUp(self):
        reset()
        self.addCleanup(reset)

    def test_creates_a_private_folder_once_and_keeps_the_users_edits(self):
        self.assertEqual(HOME / "assistant", assistant.folder())
        self.assertIsNone(assistant.setup(lambda p: False))
        d = assistant.folder()
        self.assertEqual(0o700, mode(d))
        self.assertEqual(0o600, mode(d / "connections.json"))
        self.assertEqual({}, json.loads((d / "connections.json").read_text())["mcpServers"])
        text = (d / "CLAUDE.md").read_text()
        self.assertIn(assistant.SAFETY_RULE, text)
        self.assertIn("~/.local/share/claude-control/memory", text)
        (d / "CLAUDE.md").write_text("mine")
        write_connections({"a": GOOD})
        before = (d / "connections.json").read_text()
        self.assertIsNone(assistant.setup(lambda p: False))
        self.assertEqual("mine", (d / "CLAUDE.md").read_text())
        self.assertEqual(before, (d / "connections.json").read_text())

    def test_a_folder_the_user_already_had_needs_trust_and_stays_untouched_until_opened(self):
        d = assistant.folder()
        d.mkdir()
        (d / "notes.txt").write_text("x")
        self.assertIn("already holds other files", assistant.setup(lambda p: False, opening=True))
        self.assertIsNone(assistant.setup(lambda p: True))
        self.assertEqual(["notes.txt"], [p.name for p in d.iterdir()])
        self.assertIsNone(assistant.setup(lambda p: True, opening=True))
        self.assertTrue((d / "CLAUDE.md").is_file())

    def test_a_file_in_the_way_is_reported(self):
        assistant.folder().write_text("x")
        self.addCleanup(assistant.folder().unlink)
        self.assertIn("is a file", assistant.setup(lambda p: True))

    def test_the_agent_sets_it_up_when_it_starts(self):
        home = TMP / "boot-home"
        home.mkdir()
        self.addCleanup(shutil.rmtree, home, True)
        env = {**os.environ, "HOME": str(home), "RC_WEB_ALLOW": "owner@example.com", "RC_WEB_PORT": "0",
               "XDG_CONFIG_HOME": str(home / ".config"), "XDG_CACHE_HOME": str(home / ".cache"),
               "XDG_DATA_HOME": str(home / ".data"), "RC_ASSISTANT_DIR": ""}
        p = subprocess.Popen([sys.executable, "-I", str(AGENT / "rc-web" / "server.py")], env=env,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.time() + 15
            while not (home / "assistant" / "connections.json").exists() and time.time() < deadline:
                time.sleep(0.05)
            self.assertTrue((home / "assistant" / "connections.json").is_file())
            self.assertFalse((home / ".cache" / "claude-rc" / "chats").exists())  # nothing started
        finally:
            p.terminate()
            p.wait()


class ConnectionsTest(unittest.TestCase):
    def setUp(self):
        reset()
        self.addCleanup(reset)
        assistant.setup(lambda p: False)

    def parse(self, servers, raw=None, env=None):
        return assistant.parse_connections(write_connections(servers, raw), env or {})

    def test_bad_entries_are_left_out_one_by_one(self):
        good, bad, error = self.parse({
            "//": "x", "ok": GOOD, "web": REMOTE, "claude_rc": GOOD, "odd name " + TOKEN: GOOD, "none": {},
            "args": {"command": "x", "args": TOKEN}, "env": {"command": "x", "env": {"A": 1}}, "list": [],
            "nourl": {"type": "http"}, "sdk": {"type": "sdk"}, "kind": {"type": ["x"]},
            "var": {"command": "x", "args": ["${NOT_SET}"]}, "vardefault": {"command": "x", "args": ["${NOT_SET:-a}"]},
        })
        self.assertIsNone(error)
        self.assertEqual({"ok", "web", "vardefault"}, set(good))
        self.assertEqual({"claude_rc", "connection 5", "none", "args", "env", "list", "nourl", "sdk", "kind", "var"},
                         {n for n, _ in bad})
        self.assertNotIn(TOKEN, repr(bad))

    def test_a_variable_the_agent_has_is_fine(self):
        good, bad, _ = self.parse({"a": {"command": "x", "args": ["${SET}"]}}, env={"SET": "1"})
        self.assertEqual((["a"], []), (list(good), bad))

    def test_malformed_files_load_nothing_and_never_quote_themselves(self):
        for raw in ('{"mcpServers": {' + TOKEN, "[]", '{"mcpServers": []}', "", "[" * 100_000, "x" * 300_000):
            good, bad, error = self.parse(None, raw)
            self.assertEqual(({}, []), (good, bad))
            self.assertIn("no connections are loaded", error)
            self.assertNotIn(TOKEN, error)
        (assistant.folder() / "connections.json").write_bytes(b"\xff\xfe\x00")
        self.assertIsNotNone(assistant.parse_connections(assistant.folder() / "connections.json", {})[2])
        (assistant.folder() / "connections.json").unlink()
        self.assertIn("missing", assistant.parse_connections(assistant.folder() / "connections.json", {})[2])

    def test_the_file_is_made_private(self):
        p = write_connections({"a": GOOD})
        p.chmod(0o644)
        assistant.parse_connections(p, {})
        self.assertEqual(0o600, mode(p))

    def test_errors_are_explained_never_quoted(self):
        for text, want in (("spawn npx ENOENT", "wasn't found"), ("connect ECONNREFUSED", "couldn't be reached"),
                           ("HTTP 401", "sign-in"), ("timed out after 30000ms", "too long"), ("HTTP 503", "answered"),
                           ("MCP error -32000: Connection closed", "stopped right after"), ("???", "didn't start"),
                           (None, "didn't start"), ({"a": 1}, "didn't start")):
            said = assistant.explain("failed", f"{text} {TOKEN}" if isinstance(text, str) else text)
            self.assertIn(want, said)
            self.assertNotIn(TOKEN, said)
        self.assertIn("sign-in", assistant.explain("needs-auth", None))


class HomeChatTest(ChatTest):
    """Uses ChatTest's agent and helpers; its own tests run in test_chat."""

    def setUp(self):
        super().setUp()
        reset()
        self.addCleanup(reset)
        (TMP / "fake-claude.log").unlink(missing_ok=True)

    def open(self, folder=".assistant", **extra):
        code, body = self.post("/api/v1/chat/start", {"folder": folder, **extra})
        self.assertEqual(200, code, body)
        return body["chat"]["id"]

    def state(self):
        code, body = self.get("/api/v1/assistant")
        self.assertEqual(200, code, body)
        self.assertNotIn(TOKEN, json.dumps(body))
        return body

    def settled(self):
        deadline = time.time() + 15
        while time.time() < deadline:
            s = self.state()
            if all(c["state"] in ("started", "failed") for c in s["connections"]):
                return {c["name"]: (c["state"], c["error"]) for c in s["connections"]}
            time.sleep(0.1)
        self.fail(s)

    @staticmethod
    def argvs():
        return [e["data"] for e in fake_log() if e["kind"] == "argv"]

    def test_info_has_the_features_and_the_endpoint_needs_a_signature(self):
        self.assertLessEqual({"assistant", "quick_question"}, set(self.get("/api/v1/info")[1]["features"]))
        self.assertEqual(401, self.agent.request("GET", "/api/v1/assistant")[0])

    def test_home_talks_without_a_trust_question_and_is_not_a_project_folder(self):
        cid = self.open()
        self.assertEqual([], self.argvs())  # open and idle: no Claude, so no tokens
        self.send(cid, "hello", voice=True)
        evs = self.events_until(cid, self.ended())
        self.assertTrue(any("<spoken>" in e.get("text", "") for e in evs if e["type"] == "assistant"))
        a = self.argvs()[0]
        self.assertIn("--strict-mcp-config", a)
        self.assertIn(assistant.SAFETY_RULE, a[a.index("--append-system-prompt") + 1])
        self.assertEqual("default", a[a.index("--permission-mode") + 1])
        self.assertEqual(str(memory.root()), a[a.index("--add-dir") + 1])
        self.assertIn(f"Read(/{assistant.folder().resolve()}/connections.json)", a)
        self.assertNotIn(".assistant", [f["name"] for f in self.get("/api/v1/folders")[1]["folders"]])
        for path, body in (("action", {"action": "start"}), ("mode", {"mode": "app"}),
                           ("sessions/remote_control", {"session": "x"})):
            self.assertEqual("unknown_folder", self.post(f"/api/v1/{path}", {"folder": ".assistant", **body})[1]["code"])

    def test_home_is_the_same_chat_after_an_agent_restart(self):
        cid = self.open()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        self.agent.close()
        chat.stop_runner(chat.chat_dir(cid))
        self.agent = type(self.agent)()
        self.assertEqual(cid, self.open())
        self.send(cid, "again")
        self.events_until(cid, self.ended(2))
        self.assertIn("--resume", self.argvs()[-1])

    def test_connections_report_names_and_states_and_leak_nothing(self):
        assistant.setup(chat.trusted)
        write_connections({"good": GOOD, "bad": BAD, "web": REMOTE, "broken": {"args": [TOKEN]}})
        self.assertEqual({"good": "not_started", "bad": "not_started", "web": "not_started", "broken": "failed"},
                         {c["name"]: c["state"] for c in self.state()["connections"]})
        cid = self.open()
        self.send(cid, "hello")
        evs = self.events_until(cid, self.ended())
        self.assertEqual({"good": ("started", None), "web": ("started", None),
                          "bad": ("failed", "Its command wasn't found on this PC."),
                          "broken": ("failed", "Its entry needs a command, or a type and a url.")}, self.settled())
        d = chat.chat_dir(cid)
        self.assertEqual(0o600, mode(d / "connections.mcp.json"))
        self.assertNotIn(TOKEN, json.dumps(evs) + json.dumps(self.argvs()))
        # Nothing but the config for the running Claude holds a secret, and it goes when Claude does.
        chat.stop_runner(d)
        for f in d.rglob("*"):
            if f.is_file():
                self.assertNotIn(TOKEN.encode(), f.read_bytes(), f)

    def test_a_crash_says_nothing_from_claudes_stderr(self):
        cid = self.open()
        self.send(cid, "crash")
        evs = self.events_until(cid, self.ended())
        self.assertIn("stopped unexpectedly", evs[-1].get("error") or evs[-2].get("error"))
        self.assertFalse((chat.chat_dir(cid) / "claude.stderr").exists())

    def test_a_malformed_or_missing_file_does_not_stop_the_chat(self):
        assistant.setup(chat.trusted)
        write_connections(None, "{" + TOKEN)
        cid = self.open()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        self.assertIn("isn't valid JSON (line 1)", self.state()["connectionsError"])
        (assistant.folder() / "connections.json").unlink()
        self.send(cid, "again")
        evs = self.events_until(cid, self.ended(2))
        self.assertTrue(all(e["ok"] for e in evs if e["type"] == "turn_end"))

    def test_an_edited_file_is_used_by_the_next_message(self):
        cid = self.open()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        write_connections({"good": GOOD})
        self.assertEqual("not_started", self.state()["connections"][0]["state"])
        self.send(cid, "again")
        evs = self.events_until(cid, self.ended(2))
        self.assertTrue(all(e["ok"] for e in evs if e["type"] == "turn_end"))
        self.assertEqual({"good": ("started", None)}, self.settled())
        self.assertEqual(2, len(self.argvs()))

    def test_connections_json_cannot_be_shared(self):
        assistant.setup(chat.trusted)
        cid = self.open()
        r = chat.call(chat.chat_dir(cid), {"op": "share", "path": "connections.json"})
        self.assertFalse(r["ok"])
        self.assertTrue(chat.call(chat.chat_dir(cid), {"op": "share", "path": "CLAUDE.md"})["ok"])

    def test_home_opens_whatever_else_runs_and_puts_only_home_chats_to_sleep(self):
        with mock.patch.object(chat, "MAX_RUNNING", 1):
            other = self.start(new=True)
            first = self.open()
            second = self.open(new=True)
            self.assertNotEqual(first, second)
            self.assertTrue(chat.runner_state(chat.chat_dir(other))["running"])
            self.assertFalse(chat.runner_state(chat.chat_dir(first))["running"])
        sessions = self.get("/api/v1/sessions?folder=.assistant")[1]["sessions"]
        self.assertEqual({first, second}, {s["chat"] for s in sessions})

    def test_a_folder_that_is_not_ours_says_why(self):
        assistant.folder().mkdir()
        (assistant.folder() / "x").write_text("x")
        code, body = self.post("/api/v1/chat/start", {"folder": ".assistant"})
        self.assertEqual((409, "assistant_unavailable"), (code, body["code"]))
        self.assertIn("already holds", self.state()["error"])

    # ------------------------------------------------------------------ quick questions

    def test_a_quick_question_is_fresh_and_has_only_the_index(self):
        memory.add("coffee", "Drinks oat flat whites", "user", "BODY-NOT-SENT")
        first = self.open(".quick", new=True)
        second = self.open(".quick")
        self.assertNotEqual(first, second)
        self.send(second, "what do I drink?")
        self.events_until(second, self.ended())
        a = self.argvs()[0]
        self.assertEqual("", a[a.index("--tools") + 1])
        self.assertLessEqual({"--safe-mode", "--strict-mcp-config", "--session-id"}, set(a))
        self.assertFalse({"--mcp-config", "--allowedTools", "--add-dir"} & set(a))
        prompt = Path(a[a.index("--system-prompt-file") + 1])
        self.assertEqual(0o600, mode(prompt))
        self.assertIn("- coffee: Drinks oat flat whites", prompt.read_text())
        self.assertNotIn("BODY-NOT-SENT", prompt.read_text())
        self.assertNotIn("flat whites", json.dumps(a))

    def test_quick_questions_are_tidied_and_limited(self):
        with mock.patch.object(assistant, "QUICK_KEEP", 2):
            ids = [self.open(".quick", new=True) for _ in range(4)]
        left = {m["id"] for _, m in chat.all_chats()}
        self.assertEqual(2, len(left))
        self.assertIn(ids[-1], left)
        with mock.patch.object(assistant, "QUICK_MAX_BUSY", 1):
            self.send(ids[-1], "slow")
            code, body = self.post("/api/v1/chat/start", {"folder": ".quick", "new": True})
            self.assertEqual((429, "too_many_chats"), (code, body["code"]))
        self.assertEqual(400, self.post("/api/v1/chat/start", {"folder": ".quick", "takeOver": True})[0])

    def test_the_index_is_clipped(self):
        for i in range(5):
            memory.add(f"note-{i}", "x" * 200, "user", "")
        with mock.patch.object(assistant, "MAX_INDEX_BYTES", 500):
            lines = assistant.memory_index().split("\n")
        self.assertEqual((3, "- (more notes left out)"), (len(lines), lines[-1]))


# Only this class's own tests: the inherited ones already run in test_chat.
for _name in [n for n in dir(ChatTest) if n.startswith("test_")]:
    setattr(HomeChatTest, _name, None)
del ChatTest

if __name__ == "__main__":
    unittest.main()
