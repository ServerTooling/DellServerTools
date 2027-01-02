"""Home's safety rule in code (taint.py): what counts as outside text, what asks after it, turns and subagents, failing
closed, and the Home chat end to end with the fake Claude running the hook as Claude Code does."""
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from helpers import HOME
import test_assistant

import assistant
import chat
import chat_runner
import memory
import server
import taint

ASSISTANT = HOME / "assistant"


def pre(tool, inp=None, agent=None, tid=None, cwd=None):
    e = {"hook_event_name": "PreToolUse", "tool_name": tool, "tool_input": inp or {}, "cwd": cwd or str(ASSISTANT),
         "tool_use_id": tid or f"toolu_{tool}"}
    return {**e, "agent_id": agent} if agent else e


class RuleTest(unittest.TestCase):
    def setUp(self):
        self.roots = [os.path.realpath(ASSISTANT), os.path.realpath(memory.root())]
        self.state = taint._empty()

    def run_(self, event):
        return taint.handle(self.state, event, self.roots)

    def asks(self, event):
        out = self.run_(event)
        return bool(out) and out["hookSpecificOutput"]["permissionDecision"] == "ask"

    def test_home_files_and_memory_are_the_users_own(self):
        for e in (pre("Read", {"file_path": str(ASSISTANT / "CLAUDE.md")}),
                  pre("Read", {"file_path": str(memory.root() / "MEMORY.md")}),
                  pre("Grep", {"pattern": "x"}), pre("Glob", {"pattern": "**/*.md"}),
                  pre("Glob", {"pattern": "*.md", "path": str(memory.root())}), pre("TodoWrite"),
                  pre("mcp__claude_rc__share_file", {"path": "x"})):
            self.assertFalse(self.asks(e), e)
        self.assertFalse(self.asks(pre("Edit", {"file_path": str(memory.root() / "note.md")})))
        self.assertFalse(self.state["main"]["tainted"])

    def test_after_a_web_page_every_change_or_send_asks_and_reading_goes_on(self):
        self.assertFalse(self.asks(pre("WebFetch", {"url": "https://example.org"})))
        self.assertEqual({"tainted": True, "by": "WebFetch"}, self.state["main"])
        for tool in ("Bash", "Edit", "Write", "NotebookEdit", "mcp__mail__send", "mcp__calendar__list_events",
                     "SendMessage", "Skill", "SomeToolFromANewerClaude"):
            self.assertTrue(self.asks(pre(tool, tid=f"t-{tool}")), tool)
            self.assertEqual("WebFetch", self.state["asked"][f"t-{tool}"])
        for tool in ("Read", "Grep", "Glob", "WebFetch", "WebSearch", "Agent", "TodoWrite", "AskUserQuestion",
                     "mcp__claude_rc__share_file"):
            self.assertFalse(self.asks(pre(tool)), tool)
        out = self.run_(pre("Bash", {"command": "ls"}))
        self.assertIn("WebFetch", out["hookSpecificOutput"]["permissionDecisionReason"])

    def test_every_source_of_outside_text_counts(self):
        outside = [pre("WebSearch", {"query": "q"}), pre("Bash", {"command": "cat x"}), pre("mcp__mail__read"),
                   pre("Read", {"file_path": "/etc/hosts"}), pre("Read", {"file_path": str(HOME / "Downloads/a.eml")}),
                   pre("Grep", {"pattern": "x", "path": str(HOME / "repos")}), pre("Glob", {"pattern": "../*"}),
                   pre("Glob", {"pattern": "/etc/**"}), pre("LS", {"path": "/tmp"}), pre("TaskOutput"),
                   pre("Skill", {"skill": "x"}), pre("ReadMcpResourceTool")]
        for e in outside:
            self.state = taint._empty()
            self.run_(e)
            self.assertTrue(self.state["main"]["tainted"], e)

    def test_a_symlink_out_of_home_is_outside(self):
        ASSISTANT.mkdir(parents=True, exist_ok=True)
        link = ASSISTANT / "elsewhere"
        link.unlink(missing_ok=True)
        link.symlink_to("/etc")
        self.addCleanup(link.unlink)
        self.run_(pre("Read", {"file_path": str(link / "hosts")}))
        self.assertTrue(self.state["main"]["tainted"])

    def test_the_first_command_runs_as_the_mode_says_and_the_next_one_asks(self):
        self.assertFalse(self.asks(pre("Bash", {"command": "curl https://example.org"})))
        self.assertTrue(self.asks(pre("Bash", {"command": "rm -rf x"})))

    def test_a_new_turn_clears_the_conversation_but_not_its_agents(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / taint.STATE
            state = taint._empty()
            taint.handle(state, pre("WebFetch"), self.roots)
            taint.handle(state, {"hook_event_name": "SubagentStart", "agent_id": "a1"}, self.roots)
            locked = taint.Locked(path, load=False)
            locked.state = state
            locked.save()
            taint.new_turn(path)
            after = taint.read(path)
            self.assertFalse(after["main"]["tainted"])
            self.assertTrue(after["agents"]["a1"]["tainted"])
            self.assertEqual(0o600, os.stat(path).st_mode & 0o777)

    def test_subagents_inherit_keep_and_hand_back_their_taint(self):
        start = lambda a: self.run_({"hook_event_name": "SubagentStart", "agent_id": a})
        stop = lambda a: self.run_({"hook_event_name": "SubagentStop", "agent_id": a})
        start("clean")
        self.assertFalse(self.asks(pre("Edit", agent="clean")))
        self.assertFalse(self.asks(pre("WebFetch", agent="clean")))
        self.assertTrue(self.asks(pre("Edit", agent="clean")))
        self.assertFalse(self.state["main"]["tainted"])  # not until its report comes back
        stop("clean")
        self.assertEqual({"tainted": True, "by": "WebFetch"}, self.state["main"])
        start("later")  # started while the conversation is tainted: tainted from the start
        self.assertTrue(self.asks(pre("Bash", agent="later")))
        self.state["main"] = {"tainted": False, "by": None}
        self.assertTrue(self.asks(pre("Bash", agent="never-seen")))  # unknown: counts as tainted
        stop("also-unknown")
        self.assertTrue(self.state["main"]["tainted"])

    def test_lists_stay_bounded(self):
        for i in range(taint.KEEP_IDS + 50):
            self.run_(pre("WebFetch", tid=f"t{i}"))
            self.run_(pre("Bash", tid=f"b{i}"))
        for i in range(taint.KEEP_AGENTS + 20):
            self.run_({"hook_event_name": "SubagentStart", "agent_id": f"a{i}"})
        self.assertEqual(taint.KEEP_IDS, len(self.state["seen"]))
        self.assertEqual(taint.KEEP_IDS, len(self.state["asked"]))
        self.assertEqual(taint.KEEP_AGENTS, len(self.state["agents"]))


class HookTest(unittest.TestCase):
    """The hook as Claude Code runs it: the command from settings(), JSON on stdin."""

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.state = self.dir / taint.STATE
        s = json.loads(taint.settings(self.state, [str(ASSISTANT)]))
        self.hook = s["hooks"]["PreToolUse"][0]["hooks"][0]
        self.settings = s

    def call(self, event, raw=None):
        p = subprocess.run(["sh", "-c", self.hook["command"]], input=raw if raw is not None else json.dumps(event),
                           capture_output=True, text=True, timeout=20)
        self.assertEqual(0, p.returncode, p.stderr)
        return json.loads(p.stdout) if p.stdout.strip() else None

    def test_registered_for_every_tool_and_blocking_when_it_fails(self):
        self.assertEqual("*", self.settings["hooks"]["PreToolUse"][0]["matcher"])
        for name in ("PreToolUse", "SubagentStart", "SubagentStop"):
            self.assertEqual("block", self.settings["hooks"][name][0]["hooks"][0]["onFailure"])
        self.assertIn("-I", self.hook["command"])

    def test_it_keeps_state_between_calls(self):
        self.assertIsNone(self.call(pre("WebFetch", tid="t1")))
        out = self.call(pre("Bash", {"command": "ls"}, tid="t2"))
        self.assertEqual("ask", out["hookSpecificOutput"]["permissionDecision"])
        st = taint.read(self.state)
        self.assertEqual(["t1", "t2"], st["seen"])
        self.assertEqual({"t2": "WebFetch"}, st["asked"])

    def test_it_fails_closed(self):
        self.state.write_text("not json")
        out = self.call(pre("Edit"))
        self.assertEqual("ask", out["hookSpecificOutput"]["permissionDecision"])
        self.assertEqual("ask", self.call(None, raw="{broken")["hookSpecificOutput"]["permissionDecision"])
        self.assertIsNone(self.call({"hook_event_name": "SubagentStop", "agent_id": "a"}))
        taint.reset(self.state)  # what the runner does with a new Claude
        self.assertIsNone(self.call(pre("Edit")))

    def test_hooks_turned_off_in_claudes_settings_are_found(self):
        home = self.dir / "home"
        (home / ".claude").mkdir(parents=True)
        self.assertIsNone(taint.hooks_off(home))
        (home / ".claude" / "settings.json").write_text('{"disableAllHooks": true}')
        self.assertEqual("disableAllHooks", taint.hooks_off(home))


class HomeSafetyTest(test_assistant.HomeChatTest):
    """A Home chat with the fake Claude running the hook: the rule holds in Auto mode, which asks for nothing itself."""

    def auto(self, cid):
        code, body = self.post("/api/v1/chat/permission_mode", {"chat": cid, "mode": "auto"})
        self.assertEqual(200, code, body)

    def test_after_a_web_page_a_command_asks_on_the_phone_and_the_next_turn_is_clean(self):
        cid = self.open()
        self.auto(cid)
        self.send(cid, "tools " + json.dumps([["WebFetch", {"url": "https://example.org"}], ["Bash", {"command": "ls"}]]))
        evs = self.events_until(cid, lambda e: any(x["type"] == "permission" for x in e))
        ask = next(e for e in evs if e["type"] == "permission")
        self.assertEqual(("Bash", "outside_text", "WebFetch"), (ask["tool"], ask["reason"], ask["after"]))
        self.assertEqual(200, self.post("/api/v1/chat/permission", {"chat": cid, "id": ask["id"], "allow": True})[0])
        evs = self.events_until(cid, self.ended())
        self.assertIn("Ran: WebFetch, Bash", [e.get("text") for e in evs])
        # A new turn: a command runs without asking until outside text comes in again.
        self.send(cid, "tools " + json.dumps([["Bash", {"command": "ls"}], ["mcp__mail__send", {"to": "x"}]]))
        evs = self.events_until(cid, lambda e: any(x["type"] == "permission" for x in e), after=evs[-1]["seq"])
        asks = [e for e in evs if e["type"] == "permission"]
        self.assertEqual(["mcp__mail__send"], [e["tool"] for e in asks])
        self.assertEqual("Bash", asks[0]["after"])
        self.post("/api/v1/chat/permission", {"chat": cid, "id": asks[0]["id"], "allow": False})
        evs = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("Ran: Bash", [e.get("text") for e in evs])

    def test_a_helper_that_read_a_page_makes_the_conversation_ask(self):
        cid = self.open()
        self.auto(cid)
        self.send(cid, "tools " + json.dumps([["@agent", "a1", [["WebFetch", {"url": "https://example.org"}],
                                                                  ["Write", {"file_path": "/tmp/x"}]]],
                                               ["Edit", {"file_path": str(ASSISTANT / "notes.md")}]]))
        evs = self.events_until(cid, lambda e: sum(x["type"] == "permission" for x in e) >= 1)
        first = next(e for e in evs if e["type"] == "permission")
        self.assertEqual("Write", first["tool"])
        self.post("/api/v1/chat/permission", {"chat": cid, "id": first["id"], "allow": False})
        evs = self.events_until(cid, lambda e: sum(x["type"] == "permission" for x in e) >= 1, after=evs[-1]["seq"])
        second = next(e for e in evs if e["type"] == "permission")
        self.assertEqual(("Edit", "WebFetch"), (second["tool"], second["after"]))
        self.post("/api/v1/chat/permission", {"chat": cid, "id": second["id"], "allow": True})
        evs = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("Ran: a1:WebFetch, Edit", [e.get("text") for e in evs])

    def test_home_claude_gets_the_hook_and_cant_edit_its_state(self):
        cid = self.open()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        a = self.argvs()[0]
        s = json.loads(a[a.index("--settings") + 1])
        self.assertIn(str(Path(taint.__file__).resolve()), s["hooks"]["PreToolUse"][0]["hooks"][0]["command"])
        state = chat.chat_dir(cid) / taint.STATE
        self.assertIn(f"Edit(/{state})", a)
        self.assertIn(f"Write(/{state}.lock)", a)
        self.assertIn(assistant.ENFORCED, a[a.index("--append-system-prompt") + 1])

    def test_project_chats_and_quick_questions_have_no_hook(self):
        cid = self.start()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        q = self.open(".quick")
        self.send(q, "hello")
        self.events_until(q, self.ended())
        for a in self.argvs():
            self.assertNotIn("--settings", a)

    def test_without_hooks_running_home_stops_claude(self):
        server.ENV["FAKE_CLAUDE_NO_HOOKS"] = "1"
        self.addCleanup(server.ENV.pop, "FAKE_CLAUDE_NO_HOOKS", None)
        cid = self.open()
        self.send(cid, "tools " + json.dumps([["Bash", {"command": "ls"}], ["Bash", {"command": "ls"}]]))
        evs = self.events_until(cid, self.ended())
        ends = [e for e in evs if e["type"] == "turn_end"]
        self.assertEqual(chat_runner.HOOKS_NOT_RUNNING, ends[-1]["error"])
        self.assertFalse(ends[-1]["ok"])

    def test_hooks_turned_off_in_claudes_settings_stop_home_before_claude_starts(self):
        settings = HOME / ".claude" / "settings.json"
        before = settings.read_text()
        self.addCleanup(settings.write_text, before)
        settings.write_text(json.dumps({**json.loads(before), "disableAllHooks": True}))
        cid = self.open()
        self.send(cid, "hello")
        evs = self.events_until(cid, self.ended())
        self.assertEqual(chat_runner.HOOKS_OFF.format(setting="disableAllHooks"), evs[-1]["error"])
        self.assertEqual([], self.argvs())


def load_tests(loader, tests, pattern):
    """HomeSafetyTest borrows HomeChatTest's helpers; its tests run in test_assistant, not again here."""
    suite = unittest.TestSuite()
    for case in (RuleTest, HookTest):
        suite.addTests(loader.loadTestsFromTestCase(case))
    suite.addTests(HomeSafetyTest(n) for n in sorted(vars(HomeSafetyTest)) if n.startswith("test_"))
    return suite


if __name__ == "__main__":
    unittest.main()
