"""In-app chats end to end: the real agent, chat runner and MCP server, with tests/fake_claude.py as Claude."""
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import time
import unittest
import uuid

from helpers import HOME, RC_UP, ROOT, TMP, Running, calls, server

import chat

SECRET = "ab" * 32
PNG = bytes.fromhex("89504e470d0a1a0a") + b"\0" * 64


def fake_log():
    try:
        return [json.loads(line) for line in (TMP / "fake-claude.log").read_text().splitlines()]
    except OSError:
        return []


def trust(*names):
    (HOME / ".claude.json").write_text(json.dumps(
        {"projects": {str((ROOT / n).resolve()): {"hasTrustDialogAccepted": True} for n in names}}))


class ChatTest(unittest.TestCase):
    def setUp(self):
        trust("myproject")
        chat.set_in_app(ROOT / "myproject", False)
        chat.set_in_app(ROOT / "other", False)
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)

    def tearDown(self):
        for _, m in chat.all_chats():
            chat.delete_chat(m["id"])
        chat.set_in_app(ROOT / "myproject", False)
        (HOME / ".claude.json").unlink(missing_ok=True)
        chat.ARCHIVED_FILE.unlink(missing_ok=True)
        # Conversations a test wrote would be the next test's "newest conversation" (and its history).
        shutil.rmtree(HOME / ".claude" / "projects", ignore_errors=True)
        RC_UP.unlink(missing_ok=True)
        for f in chat.STATE_DIR.glob("*.resume"):
            f.unlink()
        self.agent.close()

    # ------------------------------------------------------------------ helpers

    def post(self, path, body):
        return self.agent.signed("POST", path, body, secret=SECRET)

    def get(self, path, headers=None):
        return self.agent.signed("GET", path, secret=SECRET, headers=headers)

    def in_app(self, folder="myproject"):
        code, body = self.post("/api/v1/mode", {"folder": folder, "mode": "app"})
        self.assertEqual(200, code, body)
        return body

    def start(self, new=False):
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "new": new})
        self.assertEqual(200, code, body)
        return body["chat"]["id"]

    def send(self, cid, text, voice=False, files=None, mid=None):
        mid = mid or uuid.uuid4().hex
        code, body = self.post("/api/v1/chat/send", {"chat": cid, "id": mid, "text": text, "voice": voice,
                                                     "files": files or []})
        self.assertEqual(200, code, body)
        return mid, body

    def events_until(self, cid, pred, after=0, timeout=20):
        got = []
        deadline = time.time() + timeout
        while time.time() < deadline:
            code, body = self.get(f"/api/v1/chat/events?chat={cid}&after={after}&wait=2")
            self.assertEqual(200, code, body)
            got += body["events"]
            after = body["last"]
            if pred(got):
                return got
        self.fail(f"timed out; events: {got}")

    @staticmethod
    def ended(n=1):
        return lambda evs: sum(1 for e in evs if e["type"] == "turn_end") >= n

    # ------------------------------------------------------------------ mode

    def test_in_app_needs_trust_and_stops_remote_control(self):
        code, body = self.post("/api/v1/mode", {"folder": "other", "mode": "app"})
        self.assertEqual(409, code)
        self.assertEqual("not_trusted", body["code"])
        body = self.in_app()
        self.assertEqual("app", body["status"]["mode"])
        self.assertIn(f"stop {ROOT / 'myproject'}", calls())
        code, body = self.get("/api/v1/folders")
        modes = {f["name"]: f["mode"] for f in body["folders"]}
        self.assertEqual({"myproject": "app", "other": "rc"}, modes)

    def test_chats_run_next_to_remote_control_in_a_trusted_folder(self):
        code, body = self.post("/api/v1/chat/start", {"folder": "other"})
        self.assertEqual(409, code)
        self.assertEqual("not_trusted", body["code"])
        conv = str(uuid.uuid4())
        proj = HOME / ".claude" / "projects" / re.sub(r"[^A-Za-z0-9]", "-", str((ROOT / "myproject").resolve()))
        proj.mkdir(parents=True, exist_ok=True)
        (proj / f"{conv}.jsonl").write_text("{}\n")
        RC_UP.touch()
        before = len(calls())
        try:
            # No mode switch: Remote Control keeps running, and the first chat starts its own conversation.
            code, body = self.post("/api/v1/chat/start", {"folder": "myproject"})
            self.assertEqual(200, code, body)
            cid = body["chat"]["id"]
            self.assertNotIn(f"stop {ROOT / 'myproject'}", calls()[before:])
            self.assertNotEqual(conv, chat.read_meta(chat.chat_dir(cid))["sessionId"])
            self.assertFalse(body["chat"]["continued"])
            self.send(cid, "hello")
            self.events_until(cid, self.ended())
        finally:
            RC_UP.unlink()

    def test_starting_remote_control_by_hand_ends_in_app_mode(self):
        self.in_app()
        code, body = self.post("/api/v1/action", {"folder": "myproject", "action": "start"})
        self.assertEqual(200, code, body)
        self.assertFalse(chat.in_app(ROOT / "myproject"))

    def test_back_to_remote_control_stops_chats_and_starts_rc(self):
        cid = self.start()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        code, body = self.post("/api/v1/mode", {"folder": "myproject", "mode": "rc"})
        self.assertEqual(200, code, body)
        self.assertEqual("rc", body["status"]["mode"])
        self.assertIn(f"start {ROOT / 'myproject'}", calls())
        self.assertFalse(chat.runner_state(chat.chat_dir(cid))["running"])

    # ------------------------------------------------------------------ messages

    def test_typed_message_gets_a_streamed_reply(self):
        cid = self.start()
        mid, body = self.send(cid, "hello there")
        self.assertFalse(body["duplicate"])
        evs = self.events_until(cid, self.ended())
        user = next(e for e in evs if e["type"] == "user")
        self.assertEqual({"id": mid, "text": "hello there", "voice": False, "files": []},
                         {k: user[k] for k in ("id", "text", "voice", "files")})
        self.assertIn({"type": "assistant", "text": "You said: hello there"},
                      [{"type": e["type"], "text": e.get("text")} for e in evs if e["type"] == "assistant"])
        self.assertTrue(next(e for e in evs if e["type"] == "turn_end")["ok"])
        sent = [e["data"] for e in fake_log() if e["kind"] == "stdin" and e["data"]["type"] == "user"][-1]
        self.assertTrue(sent["message"]["content"][0]["text"].startswith("[Typed mode"))
        argv = [e["data"] for e in fake_log() if e["kind"] == "argv"][-1]
        for flag in ("-p", "--input-format", "--permission-prompt-tool", "--mcp-config"):
            self.assertIn(flag, argv)
        self.assertEqual("default", argv[argv.index("--permission-mode") + 1])
        for never in ("--model", "--effort", "--dangerously-skip-permissions", "bypassPermissions", "dontAsk"):
            self.assertNotIn(never, argv)

    def test_voice_message_asks_for_a_spoken_part(self):
        cid = self.start()
        self.send(cid, "Hi, hello, can you hear me?", voice=True)
        evs = self.events_until(cid, self.ended())
        reply = next(e for e in evs if e["type"] == "assistant")["text"]
        self.assertEqual("<spoken>Yes, I can hear you.</spoken> You said: Hi, hello, can you hear me?", reply)
        sent = [e["data"] for e in fake_log() if e["kind"] == "stdin" and e["data"]["type"] == "user"][-1]
        text = sent["message"]["content"][0]["text"]
        self.assertTrue(text.startswith("[Voice mode"))
        self.assertTrue(text.endswith("\n\nHi, hello, can you hear me?"))
        self.assertIn("warm, polite and natural", text)
        self.assertIn("one or two short sentences", text)

    def test_every_chat_is_told_to_stay_available_and_hand_work_to_background_agents(self):
        cid = self.start()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        argv = [e["data"] for e in fake_log() if e["kind"] == "argv"][-1]
        prompt = argv[argv.index("--append-system-prompt") + 1]
        self.assertIn("Stay available to talk", prompt)
        self.assertIn("run_in_background", prompt)
        self.assertIn("at most 5 background agents at once", prompt)
        # A finished helper is reported by the earlier request and its result; the app adds the "by the way".
        self.assertIn("which earlier request it was about", prompt)
        self.assertIn("without opening with \"by the way\"", prompt)
        self.assertIn("queue", prompt)

    def test_every_chat_is_told_to_keep_worktrees_inside_the_repository(self):
        cid = self.start()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        argv = [e["data"] for e in fake_log() if e["kind"] == "argv"][-1]
        prompt = argv[argv.index("--append-system-prompt") + 1]
        self.assertIn("<repo>/.claude/worktrees/<short-name>", prompt)
        self.assertIn("never anywhere else", prompt)
        self.assertIn("Give every helper you start its worktree path", prompt)
        self.assertIn("ln -s <repo>/graphify-out <worktree>/graphify-out", prompt)

    def test_a_background_task_wakes_claude_and_its_turn_is_marked_woke(self):
        cid = self.start()
        self.send(cid, "background: run the tests", voice=True)
        woke = lambda evs: any(e["type"] == "turn_end" and e.get("woke") for e in evs)
        evs = self.events_until(cid, woke)
        ends = [e for e in evs if e["type"] == "turn_end"]
        self.assertEqual([None, True], [e.get("woke") for e in ends])
        self.assertTrue(all(e["ok"] for e in ends))
        self.assertIn("<spoken>The tests finished: all pass.</spoken>", [e.get("text") for e in evs])
        counts = [e["count"] for e in evs if e["type"] == "background"]
        self.assertEqual([1, 0], counts)
        self.assertEqual(["Run the tests"], next(e for e in evs if e["type"] == "background")["tasks"])
        # The woke turn answered none of our messages: the next one still gets its own reply and turn_end.
        self.send(cid, "still there?")
        evs = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("You said: still there?", [e.get("text") for e in evs])

    def test_a_helper_is_followed_from_start_to_end_and_its_log_kept_out_of_the_chat(self):
        cid = self.start()
        self.send(cid, "background: run the tests")
        woke = lambda evs: any(e["type"] == "turn_end" and e.get("woke") for e in evs)
        evs = self.events_until(cid, woke)
        helpers = [e for e in evs if e["type"] == "helper"]
        self.assertEqual("running", helpers[0]["state"])
        self.assertEqual("completed", helpers[-1]["state"])
        h = helpers[-1]
        self.assertEqual(("agent", "Run the tests", "All tests pass."), (h["kind"], h["description"], h["summary"]))
        self.assertTrue(h["tool"].startswith("toolu_"))
        self.assertIsNotNone(h["ended"])
        self.assertGreaterEqual(h["tools"], 1)
        # The Agent call shows in the chat as a tool; the helper's own Bash call and words only in its log.
        self.assertIn(h["tool"], [e.get("id") for e in evs if e["type"] == "tool"])
        self.assertNotIn("Bash: go test ./...", [e.get("summary") for e in evs if e["type"] == "tool"])
        self.assertNotIn("All 42 tests pass.", [e.get("text") for e in evs])
        code, body = self.get(f"/api/v1/chat/helper?chat={cid}&helper={h['id']}")
        self.assertEqual(200, code, body)
        self.assertEqual("completed", body["helper"]["state"])
        self.assertEqual([("tool", "Bash: go test ./..."), ("text", "All 42 tests pass.")],
                         [(x["kind"], x["text"]) for x in body["lines"]])
        self.assertEqual([1, 2], [x["n"] for x in body["lines"]])
        self.assertEqual((2, False), (body["last"], body["more"]))
        code, body = self.get(f"/api/v1/chat/helper?chat={cid}&helper={h['id']}&after=2")
        self.assertEqual(([], 2), (body["lines"], body["last"]))

    def test_a_helper_log_prefers_claude_codes_own_transcript(self):
        cid = self.start()
        self.restart_runner(cid, FAKE_CLAUDE_SUBAGENT_TRANSCRIPT="1")
        self.send(cid, "background: run the tests")
        evs = self.events_until(cid, lambda evs: any(e["type"] == "helper" and e["state"] == "completed" for e in evs))
        h = [e for e in evs if e["type"] == "helper"][-1]
        code, body = self.get(f"/api/v1/chat/helper?chat={cid}&helper={h['id']}")
        self.assertEqual(200, code, body)
        self.assertIn("All 42 tests pass (transcript).", [x["text"] for x in body["lines"]])

    def test_helper_requests_are_checked(self):
        cid = self.start()
        code, body = self.get(f"/api/v1/chat/helper?chat={cid}&helper=a0")
        self.assertEqual((404, "unknown_helper"), (code, body["code"]))
        code, body = self.get(f"/api/v1/chat/helper?chat={cid}&helper=../../etc")
        self.assertEqual((400, "bad_request"), (code, body["code"]))
        code, body = self.get(f"/api/v1/chat/helper?chat={cid}&helper=a0&after=x")
        self.assertEqual(400, code)
        code, body = self.get("/api/v1/info")
        self.assertIn("helpers", body["features"])

    def test_a_chat_says_how_many_helpers_are_running(self):
        cid = self.start()
        self.restart_runner(cid, FAKE_CLAUDE_BG_SECONDS="4")
        self.send(cid, "background: run the tests")
        self.events_until(cid, lambda evs: any(e["type"] == "helper" for e in evs))
        code, body = self.get("/api/v1/chats?folder=myproject")
        self.assertEqual(1, next(c for c in body["chats"] if c["id"] == cid)["helpers"])
        self.events_until(cid, lambda evs: any(e["type"] == "helper" and e["state"] == "completed" for e in evs))
        code, body = self.get("/api/v1/chats?folder=myproject")
        self.assertEqual(0, next(c for c in body["chats"] if c["id"] == cid)["helpers"])

    def test_helpers_still_running_when_claude_stops_are_marked_stopped(self):
        cid = self.start()
        self.restart_runner(cid, FAKE_CLAUDE_BG_SECONDS="30")
        self.send(cid, "background: run the tests")
        evs = self.events_until(cid, lambda evs: any(e["type"] == "helper" for e in evs))
        code, _ = self.post("/api/v1/chat/stop", {"chat": cid})
        self.assertEqual(200, code)
        evs = self.events_until(cid, lambda evs: any(e["type"] == "helper" and e["state"] == "stopped" for e in evs),
                                after=evs[-1]["seq"])
        h = [e for e in evs if e["type"] == "helper"][-1]
        code, body = self.get(f"/api/v1/chat/helper?chat={cid}&helper={h['id']}")
        self.assertEqual("stopped", body["helper"]["state"])

    def test_a_message_sent_while_a_background_task_runs_is_answered_at_once(self):
        cid = self.start()
        self.send(cid, "background: run the tests")
        evs = self.events_until(cid, self.ended())
        self.send(cid, "how is it going?")
        evs = self.events_until(cid, lambda e: any(x.get("text") == "You said: how is it going?" for x in e),
                                after=evs[-1]["seq"])
        self.assertFalse(any(e.get("woke") for e in evs if e["type"] == "turn_end"))

    def busy(self, cid):
        code, body = self.get("/api/v1/chats?folder=myproject")
        return next(c for c in body["chats"] if c["id"] == cid)["busy"]

    def restart_runner(self, cid, **env):
        d = chat.chat_dir(cid)
        chat.stop_runner(d)
        chat.ensure_runner(d, {**server.ENV, **env})

    def assert_folded(self, cid):
        """A message sent mid-turn that Claude takes into the running turn: one reply, and still a turn_end per
        message, so the chat goes idle and the next message gets its own turn."""
        self.send(cid, "fold: look at this")
        evs = self.events_until(cid, lambda e: any(x["type"] == "user" for x in e))
        time.sleep(0.3)  # the turn is running
        self.send(cid, "and this too")
        evs = self.events_until(cid, self.ended(2), timeout=30)
        ends = [e for e in evs if e["type"] == "turn_end"]
        self.assertEqual([None, True], [e.get("folded") for e in ends])
        self.assertTrue(all(e["ok"] and not e.get("woke") for e in ends))
        self.assertEqual(["You said: fold: look at this Also: and this too"],
                         [e["text"] for e in evs if e["type"] == "assistant"])
        deadline = time.time() + 5
        while self.busy(cid) and time.time() < deadline:
            time.sleep(0.1)
        self.assertFalse(self.busy(cid))
        self.send(cid, "next one")
        more = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("You said: next one", [e.get("text") for e in more])
        self.assertFalse(any(e.get("folded") for e in more if e["type"] == "turn_end"))
        return evs

    def test_a_message_folded_into_the_running_turn_ends_with_it(self):
        cid = self.start()
        mark = len(fake_log())
        self.assert_folded(cid)
        # Each message carries a uuid, and Claude listed both in the one result.
        sent = [m["data"] for m in fake_log()[mark:] if m["kind"] == "stdin" and m["data"].get("type") == "user"]
        self.assertTrue(all(m.get("uuid") for m in sent))
        self.assertEqual(len(sent), len({m["uuid"] for m in sent}))

    def test_without_message_uuids_claude_going_idle_ends_folded_messages(self):
        cid = self.start()
        self.restart_runner(cid, FAKE_CLAUDE_NO_UUIDS="1")
        self.assert_folded(cid)

    def test_a_subagent_hand_back_wakes_claude_and_its_turn_is_marked_woke(self):
        cid = self.start()
        self.send(cid, "handback: run the tests")
        evs = self.events_until(cid, lambda e: any(x["type"] == "turn_end" and x.get("woke") for x in e))
        ends = [e for e in evs if e["type"] == "turn_end"]
        self.assertEqual([None, True], [e.get("woke") for e in ends])
        self.assertFalse(self.busy(cid))
        # The hand-back answered no message of ours: the next one gets its own reply and turn_end.
        self.send(cid, "still there?")
        more = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("You said: still there?", [e.get("text") for e in more])
        self.assertFalse(any(e.get("woke") for e in more if e["type"] == "turn_end"))

    def test_only_messages_from_elsewhere_are_woke(self):
        import chat_runner
        r = chat_runner.Runner.__new__(chat_runner.Runner)
        logged = []
        r.log = type("L", (), {"append": lambda self, t, **f: logged.append((t, f))})()
        r.lock = __import__("threading").RLock()
        r.queue_cv = __import__("threading").Condition(r.lock)
        r.partial_path = TMP / "no-partial.json"
        r.partial = {"text": ""}
        for name, val in dict(compacting=None, turn_context=0, context=0, measure_floor=False, compact_floor=0,
                              interrupted=False, uuids_seen=False, last_result=0.0, last_activity=0.0,
                              restart_for_mode=False, asks={}, background=0, queue=[], stopping=False,
                              proc=None).items():
            setattr(r, name, val)
        for origin, woke in [(None, False), ({"kind": "human"}, False), ({"kind": "peer", "from": "a1"}, True),
                             ({"kind": "task-notification", "producer": "session-task"}, True),
                             ({"kind": "coordinator"}, True)]:
            r.pending, r.inflight = 1, [["u1", 0.0]]
            logged.clear()
            r.on_result({"type": "result", "subtype": "success", "is_error": False, **({"origin": origin} if origin else {})})
            self.assertEqual(woke, bool(logged[0][1].get("woke")), origin)
            self.assertEqual(1 if woke else 0, r.pending, origin)
        # A turn Claude started by itself that took a message of ours in answers it.
        r.pending, r.inflight = 1, [["u1", 0.0]]
        logged.clear()
        r.on_result({"type": "result", "subtype": "success", "origin": {"kind": "peer"}, "user_message_uuids": ["u1"]})
        self.assertEqual((0, None), (r.pending, logged[0][1].get("woke")))

    def test_mode_can_switch_every_message(self):
        cid = self.start()
        self.send(cid, "one", voice=True)
        self.events_until(cid, self.ended())
        self.send(cid, "two")
        evs = self.events_until(cid, self.ended(2))
        replies = [e["text"] for e in evs if e["type"] == "assistant"]
        self.assertEqual(["<spoken>Yes, I can hear you.</spoken> You said: one", "You said: two"], replies)

    # ------------------------------------------------------------------ permission mode

    def set_mode(self, cid, mode):
        return self.post("/api/v1/chat/permission_mode", {"chat": cid, "mode": mode})

    def summary(self, cid):
        return next(c for c in self.get("/api/v1/chats")[1]["chats"] if c["id"] == cid)

    def test_permission_mode_takes_only_the_listed_modes(self):
        self.assertEqual(("default", "acceptEdits", "plan", "auto"), chat.PERMISSION_MODES)
        import chat_runner
        self.assertEqual(chat.PERMISSION_MODES, chat_runner.PERMISSION_MODES)
        cid = self.start()
        self.assertEqual("default", self.summary(cid)["permissionMode"])
        for bad in ("bypassPermissions", "dontAsk", "manual", "", None, 42, ["plan"]):
            code, body = self.set_mode(cid, bad)
            self.assertEqual((400, "bad_request"), (code, body["code"]), bad)
        self.assertEqual("default", self.summary(cid)["permissionMode"])
        self.assertFalse(any("bypass" in json.dumps(e) or "dontAsk" in json.dumps(e) for e in fake_log()))

    def test_permission_mode_set_before_claude_starts_is_used_when_it_starts(self):
        cid = self.start()
        code, body = self.set_mode(cid, "acceptEdits")
        self.assertEqual((200, "acceptEdits"), (code, body["mode"]), body)
        self.assertEqual("acceptEdits", self.summary(cid)["permissionMode"])
        self.send(cid, "hello")
        evs = self.events_until(cid, self.ended())
        self.assertEqual([("acceptEdits", None)], [(e["mode"], e.get("requested")) for e in evs if e["type"] == "mode"])
        argv = [e["data"] for e in fake_log() if e["kind"] == "argv"][-1]
        self.assertEqual("acceptEdits", argv[argv.index("--permission-mode") + 1])

    def test_permission_mode_changes_while_claude_runs_without_a_restart(self):
        cid = self.start()
        self.send(cid, "hello")
        evs = self.events_until(cid, self.ended())
        starts = sum(1 for e in fake_log() if e["kind"] == "argv")
        code, _ = self.set_mode(cid, "plan")
        self.assertEqual(200, code)
        evs = self.events_until(cid, lambda got: any(e["type"] == "mode" for e in got), after=evs[-1]["seq"])
        self.assertEqual("plan", next(e for e in evs if e["type"] == "mode")["mode"])
        asked = [e["data"]["request"] for e in fake_log()
                 if e["kind"] == "stdin" and e["data"]["type"] == "control_request"]
        self.assertIn({"subtype": "set_permission_mode", "mode": "plan"}, asked)
        self.send(cid, "two")
        self.events_until(cid, self.ended(2))
        self.assertEqual(starts, sum(1 for e in fake_log() if e["kind"] == "argv"), "same Claude, no restart")
        self.assertEqual("plan", self.summary(cid)["permissionMode"])

    def test_auto_that_isnt_available_says_which_mode_claude_is_in(self):
        server.ENV["FAKE_CLAUDE_NO_AUTO"] = "1"
        try:
            cid = self.start()
            self.set_mode(cid, "auto")
            self.send(cid, "hello")
            evs = self.events_until(cid, self.ended())
        finally:
            server.ENV.pop("FAKE_CLAUDE_NO_AUTO", None)
        modes = [e for e in evs if e["type"] == "mode"]
        self.assertEqual("auto", modes[0]["mode"])
        self.assertEqual(("default", "auto"), (modes[-1]["mode"], modes[-1]["requested"]))
        self.assertEqual("default", self.summary(cid)["permissionMode"])

    def test_an_older_claude_restarts_in_the_new_mode_and_resumes(self):
        server.ENV["FAKE_CLAUDE_NO_MODE_CONTROL"] = "1"
        try:
            cid = self.start()
            self.send(cid, "hello")
            evs = self.events_until(cid, self.ended())
            self.set_mode(cid, "acceptEdits")
            self.events_until(cid, lambda got: any(e["type"] == "mode" for e in got), after=evs[-1]["seq"])
            self.send(cid, "two")
            self.events_until(cid, self.ended(2))
        finally:
            server.ENV.pop("FAKE_CLAUDE_NO_MODE_CONTROL", None)
        argvs = [e["data"] for e in fake_log() if e["kind"] == "argv"]
        last = argvs[-1]
        self.assertEqual("acceptEdits", last[last.index("--permission-mode") + 1])
        self.assertIn("--resume", last)

    def test_a_message_of_the_most_characters_is_sent_whole_even_at_the_worst_escaping(self):
        cid = self.start()
        for n, text in enumerate(("a" * chat.MAX_TEXT,                      # plain
                                  "\x01" * chat.MAX_TEXT,                   # \u0001: 6 bytes each
                                  "\U0001F600" * chat.MAX_TEXT,             # a surrogate pair: 12 bytes each
                                  "\"" * chat.MAX_TEXT)):
            raw = json.dumps({"chat": cid, "id": f"long-message-{n}", "text": text, "voice": False, "files": []}).encode()
            self.assertLessEqual(len(raw), server.CHAT_SEND_MAX_BODY)
            code, body = self.agent.signed("POST", "/api/v1/chat/send", raw=raw, secret=SECRET)
            self.assertEqual(200, code, body)
            self.events_until(cid, self.ended(n + 1))
        users = [e["text"] for e in self.get(f"/api/v1/chat/events?chat={cid}&after=0&wait=0")[1]["events"]
                 if e["type"] == "user"]
        self.assertEqual(4, len(users))
        self.assertEqual(chat.MAX_TEXT, len(users[2]))
        self.assertTrue(all(len(u) == chat.MAX_TEXT for u in users))
        heard = [e["data"] for e in fake_log() if e["kind"] == "stdin" and e["data"]["type"] == "user"]
        self.assertIn("\U0001F600" * chat.MAX_TEXT, json.dumps(heard[-2], ensure_ascii=False))

    def test_a_message_over_the_limit_is_a_400_and_other_endpoints_stay_at_4096_bytes(self):
        cid = self.start()
        code, body = self.post("/api/v1/chat/send", {"chat": cid, "id": "too-long-1", "text": "a" * (chat.MAX_TEXT + 1)})
        self.assertEqual((400, "bad_request"), (code, body["code"]))
        self.assertIn(str(chat.MAX_TEXT), body["error"])
        # Past the body limit itself: 413 before anything is checked.
        code, body = self.post("/api/v1/chat/send", {"chat": cid, "id": "too-long-2",
                                                     "text": "\U0001F600" * chat.MAX_TEXT * 2})
        self.assertEqual((413, "too_large"), (code, body["code"]))
        # Everything else keeps 4096, chat endpoints included, and so do near misses of the send path.
        for path in ("/api/v1/chat/react", "/api/v1/chat/send/x", "/api/v1/chat/sendx", "/api/v1/action", "/api/v1/mode"):
            code, body = self.post(path, {"chat": cid, "text": "a" * 5000})
            self.assertEqual((413, "too_large"), (code, body["code"]), path)

    def test_chat_send_checks_come_in_the_same_order_whatever_the_size(self):
        big = json.dumps({"chat": "0" * 16, "id": "long-message-x", "text": "a" * 50000}).encode()
        # Not the owner: 403 before the body is read; no CSRF header: 400; unsigned: 401 (the body was read, no more).
        self.assertEqual(403, self.agent.request("POST", "/api/v1/chat/send", raw=big, login="stranger@example.com")[0])
        self.assertEqual(400, self.agent.request("POST", "/api/v1/chat/send", raw=big, headers={"X-Requested-With": None})[0])
        self.assertEqual(401, self.agent.request("POST", "/api/v1/chat/send", raw=big)[0])

    def test_resending_the_same_id_does_not_duplicate(self):
        cid = self.start()
        mid, _ = self.send(cid, "once")
        _, again = self.send(cid, "once", mid=mid)
        self.assertTrue(again["duplicate"])
        evs = self.events_until(cid, self.ended())
        time.sleep(0.5)
        evs += self.get(f"/api/v1/chat/events?chat={cid}&after={evs[-1]['seq']}&wait=0")[1]["events"]
        self.assertEqual(1, sum(1 for e in evs if e["type"] == "user"))
        self.assertEqual(1, sum(1 for e in evs if e["type"] == "turn_end"))

    def test_history_survives_the_agent_and_runner_restarting(self):
        cid = self.start()
        self.send(cid, "remember me")
        self.events_until(cid, self.ended())
        sid = chat.read_meta(chat.chat_dir(cid))["sessionId"]
        chat.stop_runner(chat.chat_dir(cid))
        self.agent.close()
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)
        evs = self.events_until(cid, lambda e: any(x.get("text") == "You said: remember me" for x in e))
        self.send(cid, "again")
        self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        argv = [e["data"] for e in fake_log() if e["kind"] == "argv"][-1]
        self.assertEqual(sid, argv[argv.index("--resume") + 1])

    def test_events_wait_returns_empty_after_the_timeout(self):
        cid = self.start()
        t = time.time()
        code, body = self.get(f"/api/v1/chat/events?chat={cid}&after=100000&wait=1")
        self.assertEqual(200, code)
        self.assertEqual([], body["events"])
        self.assertGreaterEqual(time.time() - t, 0.9)

    def test_first_chat_continues_the_folders_latest_conversation_and_new_starts_fresh(self):
        conv = str(uuid.uuid4())
        # Claude Code's folder name: every non-alphanumeric character becomes "-" (the temp dir can hold "_").
        proj = HOME / ".claude" / "projects" / re.sub(r"[^A-Za-z0-9]", "-", str((ROOT / "myproject").resolve()))
        proj.mkdir(parents=True, exist_ok=True)
        (proj / f"{conv}.jsonl").write_text("{}\n")
        for d, m in chat.all_chats():
            chat.delete_chat(m["id"])
        cid = self.start()
        self.assertEqual(conv, chat.read_meta(chat.chat_dir(cid))["sessionId"])
        self.send(cid, "continue")
        self.events_until(cid, self.ended())
        argv = [e["data"] for e in fake_log() if e["kind"] == "argv"][-1]
        self.assertEqual(conv, argv[argv.index("--resume") + 1])
        new = self.start(new=True)
        self.assertNotEqual(cid, new)
        self.assertNotEqual(conv, chat.read_meta(chat.chat_dir(new))["sessionId"])
        code, body = self.get("/api/v1/chats?folder=myproject")
        self.assertEqual({cid, new}, {c["id"] for c in body["chats"]})

    def test_several_sessions_per_folder_and_open_one_by_id(self):
        first = self.start()
        self.send(first, "one")
        self.events_until(first, self.ended())
        second = self.start(new=True)
        # Without "chat": the session used last.
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject"})
        self.assertEqual(second, body["chat"]["id"])
        # Back to the first by id; it is then the one used last, and both still exist.
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "chat": first})
        self.assertEqual(200, code, body)
        self.assertEqual(first, body["chat"]["id"])
        self.assertTrue(body["chat"]["running"])
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject"})
        self.assertEqual(first, body["chat"]["id"])
        code, body = self.get("/api/v1/chats?folder=myproject")
        self.assertEqual({first, second}, {c["id"] for c in body["chats"]})
        self.assertTrue(all(c["lastUsed"] >= c["created"] for c in body["chats"]))
        evs = self.events_until(first, lambda e: True)
        self.assertIn("one", json.dumps(evs))

    def test_open_by_id_refuses_other_folders_and_bad_requests(self):
        cid = self.start()
        trust("myproject", "other")
        code, body = self.post("/api/v1/chat/start", {"folder": "other", "chat": cid})
        self.assertEqual(404, code)
        self.assertEqual("unknown_chat", body["code"])
        for bad in ({"chat": "0" * 16}, {"chat": "../x"}, {"chat": 5}):
            code, body = self.post("/api/v1/chat/start", {"folder": "myproject", **bad})
            self.assertIn(code, (400, 404), bad)
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "chat": cid, "new": True})
        self.assertEqual(400, code)
        self.assertEqual("bad_request", body["code"])

    def test_at_the_limit_the_longest_unused_idle_session_sleeps(self):
        self.in_app()
        old = chat.MAX_RUNNING
        chat.MAX_RUNNING = 2
        try:
            a = self.start()
            b = self.start(new=True)
            os.utime(chat.chat_dir(a) / "opened", (1, 1))
            os.utime(chat.chat_dir(a) / "events.jsonl", (1, 1))
            c = self.start(new=True)
            self.assertFalse(chat.runner_state(chat.chat_dir(a))["running"])
            self.assertTrue(chat.runner_state(chat.chat_dir(b))["running"])
            self.assertTrue(chat.runner_state(chat.chat_dir(c))["running"])
            # The sleeping one opens again (another idle one makes room) with its conversation.
            code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "chat": a})
            self.assertEqual(200, code, body)
            self.assertTrue(body["chat"]["running"])
        finally:
            chat.MAX_RUNNING = old

    def conversation(self, lines, age=0):
        sid = str(uuid.uuid4())
        proj = chat.project_dir(ROOT / "myproject")
        proj.mkdir(parents=True, exist_ok=True)
        f = proj / f"{sid}.jsonl"
        f.write_text("".join(json.dumps(x) + "\n" for x in lines))
        if age:
            os.utime(f, (time.time() - age, time.time() - age))
        return sid

    def remote_conversation(self):
        """A conversation that began in Remote Control: a prompt, a tool step, a reply, then a voice-mode prompt."""
        return self.conversation([
            {"type": "summary", "summary": "Tailscale"},
            {"type": "user", "uuid": "u1", "timestamp": "2026-12-04T10:00:00.000Z",
             "message": {"role": "user", "content": "install tailscale"}},
            {"type": "assistant", "timestamp": "2026-12-04T10:00:05Z", "message": {"role": "assistant", "content": [
                {"type": "text", "text": "Checking first."},
                {"type": "tool_use", "id": "t1", "name": "Bash", "input": {"command": "which tailscale"}}]}},
            {"type": "user", "message": {"role": "user", "content": [
                {"type": "tool_result", "tool_use_id": "t1", "is_error": True, "content": "not found"}]}},
            {"type": "assistant", "isSidechain": True, "message": {"role": "assistant", "content": [
                {"type": "text", "text": "a subagent's work"}]}},
            {"type": "user", "isMeta": True, "message": {"role": "user", "content": "meta"}},
            {"type": "assistant", "message": {"role": "assistant", "content": [{"type": "text", "text": "Done."}]}},
            {"type": "user", "uuid": "u2", "message": {"role": "user", "content": [
                {"type": "text", "text": "[Voice mode: x]\n\nand now?"}]}},
            {"type": "user", "message": {"role": "user", "content": "<local-command-stdout>x</local-command-stdout>"}},
            {"type": "assistant", "message": {"role": "assistant", "content": [{"type": "text", "text": "All set."}]}},
        ])

    def test_a_chat_on_a_conversation_from_elsewhere_shows_it_from_the_start(self):
        sid = self.remote_conversation()
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        self.assertEqual(200, code, body)
        cid = body["chat"]["id"]
        evs = self.events_until(cid, lambda es: any(e["type"] == "assistant" for e in es))
        hist = [e for e in evs if e.get("history")]
        self.assertEqual(
            [("user", "install tailscale"), ("assistant", "Checking first."), ("tool", "Bash: which tailscale"),
             ("tool_done", True), ("assistant", "Done."), ("turn_end", True), ("user", "and now?"),
             ("assistant", "All set."), ("turn_end", True)],
            [(e["type"], e.get("text", e.get("summary", e.get("error", e.get("ok"))))) for e in hist])
        self.assertEqual("u1", hist[0]["id"])
        self.assertTrue(hist[6]["voice"])
        self.assertAlmostEqual(1796378400.0, hist[0]["t"], places=1)  # Claude's own times, not now
        self.assertEqual(list(range(hist[0]["seq"], hist[0]["seq"] + len(hist))), [e["seq"] for e in hist])
        # Once: messages from the app follow it, and a restarted runner doesn't load it again.
        self.send(cid, "thanks")
        self.events_until(cid, self.ended(), after=hist[-1]["seq"])
        self.post("/api/v1/chat/stop", {"chat": cid})
        self.post("/api/v1/chat/start", {"folder": "myproject", "chat": cid})
        self.send(cid, "again")
        evs = self.events_until(cid, lambda es: sum(e["type"] == "turn_end" and not e.get("history")
                                                    for e in es) >= 2)
        self.assertEqual(len(hist), sum(1 for e in evs if e.get("history")))

    def test_a_new_conversation_loads_no_history(self):
        cid = self.start(new=True)
        self.send(cid, "hi")
        evs = self.events_until(cid, self.ended())
        self.assertFalse(any(e.get("history") for e in evs))

    def test_move_a_session_to_remote_control_and_back(self):
        sid = self.remote_conversation()
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        cid = body["chat"]["id"]
        self.send(cid, "one more thing")
        self.events_until(cid, self.ended(3))
        before = len(calls())
        code, body = self.post("/api/v1/sessions/remote_control", {"folder": "myproject", "session": sid})
        self.assertEqual(200, code, body)
        path = str((ROOT / "myproject").resolve())
        self.assertEqual([f"stop {path}", f"start {path}", f"resume {sid}"],
                         [c for c in calls()[before:] if not c.startswith("check")])
        d = chat.chat_dir(cid)
        self.assertFalse(chat.runner_state(d)["running"])
        code, body = self.get("/api/v1/chats?folder=myproject")
        self.assertTrue(body["chats"][0]["movedToRemoteControl"])
        self.assertEqual([True], [s["remoteControl"] for s in self.sessions() if s["session"] == sid])
        # The app can't open it while Remote Control has it, by chat or by session; "the chat used last" skips it.
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "chat": cid})
        self.assertEqual((409, "remote_control_session"), (code, body["code"]))
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        self.assertEqual((409, "remote_control_session"), (code, body["code"]))
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject"})
        self.assertEqual(200, code, body)
        self.assertNotEqual(cid, body["chat"]["id"])
        # Remote Control has a turn of its own meanwhile.
        later = time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime(time.time() + 5))
        with open(chat.project_dir(ROOT / "myproject") / f"{sid}.jsonl", "a") as f:
            f.write(json.dumps({"type": "user", "uuid": "u3", "timestamp": later,
                                "message": {"role": "user", "content": "from the Claude app"}}) + "\n")
            f.write(json.dumps({"type": "assistant", "timestamp": later, "message": {
                "role": "assistant", "content": [{"type": "text", "text": "Answered there."}]}}) + "\n")
        # Moving it back into the app stops Remote Control and opens the same chat again, with that turn.
        before = len(calls())
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid, "takeOver": True})
        self.assertEqual(200, code, body)
        self.assertEqual(cid, body["chat"]["id"])
        self.assertFalse(body["chat"]["movedToRemoteControl"])
        self.assertIn(f"stop {path}", calls()[before:])
        evs = self.events_until(cid, lambda es: any(e.get("text") == "Answered there." for e in es))
        away = [e["text"] for e in evs if e.get("history") and e["type"] in ("user", "assistant")]
        self.assertEqual(["from the Claude app", "Answered there."], away[-2:])
        self.assertEqual(1, sum(1 for e in evs if e.get("text") == "install tailscale"))  # not loaded twice

    def test_move_to_remote_control_needs_a_conversation_and_an_idle_chat(self):
        cid = self.start(new=True)
        sid = chat.read_meta(chat.chat_dir(cid))["sessionId"]
        code, body = self.post("/api/v1/sessions/remote_control", {"folder": "myproject", "session": sid})
        self.assertEqual((409, "empty_session"), (code, body["code"]))
        code, body = self.post("/api/v1/sessions/remote_control",
                               {"folder": "myproject", "session": str(uuid.uuid4())})
        self.assertEqual((404, "unknown_session"), (code, body["code"]))
        code, body = self.post("/api/v1/sessions/remote_control", {"folder": "nope", "session": sid})
        self.assertEqual((400, "unknown_folder"), (code, body["code"]))

    def test_chats_say_which_are_archived(self):
        sid = self.remote_conversation()
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        cid = body["chat"]["id"]
        self.assertFalse(body["chat"]["archived"])
        self.assertEqual(sid, body["chat"]["session"])
        self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid, "archived": True})
        code, body = self.get("/api/v1/chats?folder=myproject")
        self.assertEqual([(cid, True)], [(c["id"], c["archived"]) for c in body["chats"]])

    def sessions(self, archived=False):
        code, body = self.get("/api/v1/sessions?folder=myproject" + ("&archived=1" if archived else ""))
        self.assertEqual(200, code, body)
        return body["sessions"]

    def test_sessions_list_every_conversation_with_resume_titles(self):
        for d, m in chat.all_chats():
            chat.delete_chat(m["id"])
        shutil.rmtree(chat.project_dir(ROOT / "myproject"), ignore_errors=True)
        old = self.conversation([{"type": "user", "message": {"role": "user", "content": "<command-name>/x"}},
                                 {"type": "user", "message": {"role": "user", "content": [
                                     {"type": "text", "text": "clean up the old worktrees"}]}}], age=3600)
        named = self.conversation([{"type": "summary", "summary": "Fix the login bug"},
                                   {"type": "user", "message": {"role": "user", "content": "the login fails"}}],
                                  age=60)
        self.in_app()
        cid = self.start(new=True)
        self.send(cid, "hello from the phone")
        self.events_until(cid, self.ended())
        got = self.sessions()
        self.assertEqual([cid, None, None], [s["chat"] for s in got])  # newest first; the chat's own entry once
        by = {s["session"]: s for s in got}
        self.assertEqual("clean up the old worktrees", by[old]["title"])
        self.assertEqual("Fix the login bug", by[named]["title"])
        self.assertEqual("hello from the phone", got[0]["title"])
        self.assertEqual(3, len(got))

    def rename(self, sid, title):
        return self.post("/api/v1/sessions/rename", {"folder": "myproject", "session": sid, "title": title})

    def test_rename_a_conversation_as_claude_does(self):
        sid = self.remote_conversation()
        code, body = self.rename(sid, "  Tailscale\n  setup ")
        self.assertEqual((200, "Tailscale setup"), (code, body.get("title")), body)
        f = chat.project_dir(ROOT / "myproject") / f"{sid}.jsonl"
        last = json.loads(f.read_text().splitlines()[-1])
        self.assertEqual({"type": "custom-title", "customTitle": "Tailscale setup", "sessionId": sid}, last)
        self.assertEqual("Tailscale setup", {s["session"]: s for s in self.sessions()}[sid]["title"])
        # A later rename wins, also one made in a terminal (/rename appends the same entry).
        with open(f, "a") as fh:
            fh.write(json.dumps({"type": "custom-title", "customTitle": "From the terminal", "sessionId": sid}) + "\n")
        self.assertEqual("From the terminal", {s["session"]: s for s in self.sessions()}[sid]["title"])
        # An in-app chat on it shows the name too, over its first prompt.
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        self.assertEqual("From the terminal", body["chat"]["title"])

    def test_a_rename_near_the_end_of_a_long_conversation_counts(self):
        filler = [{"type": "assistant", "message": {"role": "assistant", "content": [{"type": "text", "text": "x" * 1000}]}}]
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "first prompt"}}] + filler * 800)
        self.assertEqual("first prompt", {s["session"]: s for s in self.sessions()}[sid]["title"])
        self.assertEqual(200, self.rename(sid, "Long one")[0])
        self.assertEqual("Long one", {s["session"]: s for s in self.sessions()}[sid]["title"])

    def test_rename_a_new_chat_before_its_conversation_exists(self):
        self.in_app()
        cid = self.start(new=True)
        sid = chat.read_meta(chat.chat_dir(cid))["sessionId"]
        code, body = self.rename(sid, "Planned work")
        self.assertEqual(200, code, body)
        self.assertFalse((chat.project_dir(ROOT / "myproject") / f"{sid}.jsonl").exists())
        self.send(cid, "hello from the phone")
        self.events_until(cid, self.ended())
        code, body = self.get("/api/v1/chats?folder=myproject")
        self.assertEqual("Planned work", {c["id"]: c for c in body["chats"]}[cid]["title"])
        self.assertEqual("Planned work", {s["session"]: s for s in self.sessions()}[sid]["title"])

    def test_rename_refuses_bad_names_and_unknown_conversations(self):
        sid = self.remote_conversation()
        for bad in ("", "   ", "x" * 81, "bell\x07", None, 5):
            code, body = self.rename(sid, bad)
            self.assertEqual((400, "bad_title"), (code, body.get("code")), repr(bad))
        code, body = self.rename(str(uuid.uuid4()), "Name")
        self.assertEqual((404, "unknown_session"), (code, body.get("code")))
        code, body = self.rename("../../etc/passwd", "Name")
        self.assertEqual((404, "unknown_session"), (code, body.get("code")))
        code, body = self.post("/api/v1/sessions/rename", {"folder": "nope", "session": sid, "title": "Name"})
        self.assertEqual((400, "unknown_folder"), (code, body.get("code")))
        self.assertEqual("Tailscale", {s["session"]: s for s in self.sessions()}[sid]["title"])

    def test_open_a_conversation_resumes_it_in_a_new_chat_and_archive_hides_it(self):
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "earlier work"}}])
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        self.assertEqual(200, code, body)
        cid = body["chat"]["id"]
        self.assertEqual(sid, chat.read_meta(chat.chat_dir(cid))["sessionId"])
        self.send(cid, "go on")
        self.events_until(cid, self.ended(2))  # its earlier turn (history), then this one
        argv = [e["data"] for e in fake_log() if e["kind"] == "argv"][-1]
        self.assertEqual(sid, argv[argv.index("--resume") + 1])
        # The same conversation again opens the same chat.
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        self.assertEqual(cid, body["chat"]["id"])
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid, "archived": True})
        self.assertEqual(200, code, body)
        self.assertNotIn(sid, [s["session"] for s in self.sessions()])
        self.assertEqual([sid], [s["session"] for s in self.sessions(archived=True)])
        self.assertFalse(chat.runner_state(chat.chat_dir(cid))["running"])
        self.assertTrue((chat.project_dir(ROOT / "myproject") / f"{sid}.jsonl").is_file())  # never deleted
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid, "archived": False})
        self.assertIn(sid, [s["session"] for s in self.sessions()])

    def test_opening_an_archived_conversation_brings_it_back(self):
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "x"}}])
        self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid, "archived": True})
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        self.assertEqual(200, code, body)
        self.assertIn(sid, [s["session"] for s in self.sessions()])

    def clean_folder(self):
        for d, m in chat.all_chats():
            chat.delete_chat(m["id"])
        proj = chat.project_dir(ROOT / "myproject")
        proj.mkdir(parents=True, exist_ok=True)
        for f in proj.glob("*.jsonl"):
            f.unlink()

    def archive(self, sid):
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid, "archived": True})
        self.assertEqual(200, code, body)

    def test_all_archived_starts_a_new_session_and_leaves_them_archived(self):
        self.clean_folder()
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "old"}}])
        self.archive(sid)
        cid = self.start()
        self.assertNotEqual(sid, chat.read_meta(chat.chat_dir(cid))["sessionId"])
        self.assertFalse(chat.read_meta(chat.chat_dir(cid))["continued"])
        self.assertEqual([sid], [s["session"] for s in self.sessions(archived=True)])
        self.assertIn(sid, chat.archived_sessions())

    def test_newest_archived_continues_the_older_open_conversation(self):
        self.clean_folder()
        older = self.conversation([{"type": "user", "message": {"role": "user", "content": "a"}}], age=100)
        newer = self.conversation([{"type": "user", "message": {"role": "user", "content": "b"}}])
        self.archive(newer)
        cid = self.start()
        self.assertEqual(older, chat.read_meta(chat.chat_dir(cid))["sessionId"])
        self.assertIn(newer, chat.archived_sessions())

    def test_take_over_still_continues_an_archived_newest_conversation(self):
        self.clean_folder()
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "rc"}}])
        self.archive(sid)
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "takeOver": True})
        self.assertEqual(200, code, body)
        self.assertEqual(sid, chat.read_meta(chat.chat_dir(body["chat"]["id"]))["sessionId"])

    def test_remote_controls_conversation_needs_take_over(self):
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "rc work"}}])
        self.in_app()
        RC_UP.touch()
        try:
            code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
            self.assertEqual(409, code)
            self.assertEqual("remote_control_session", body["code"])
            before = len(calls())
            code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "takeOver": True})
            self.assertEqual(200, code, body)
            self.assertIn(f"stop {ROOT / 'myproject'}", calls()[before:])
            self.assertEqual(sid, chat.read_meta(chat.chat_dir(body["chat"]["id"]))["sessionId"])
        finally:
            RC_UP.unlink()

    def test_archiving_remote_controls_conversation_asks_then_stops_remote_control(self):
        sid = self.remote_conversation()
        self.post("/api/v1/sessions/remote_control", {"folder": "myproject", "session": sid})  # RC resumes it
        self.assertEqual(sid, chat.rc_resume_session(ROOT / "myproject"))
        path = str((ROOT / "myproject").resolve())
        before = len(calls())
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid, "archived": True})
        self.assertEqual((409, "remote_control_session"), (code, body["code"]))
        self.assertNotIn(f"stop {path}", calls()[before:])
        self.assertNotIn(sid, chat.archived_sessions())
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid, "archived": True,
                                                            "stopRemoteControl": True})
        self.assertEqual(200, code, body)
        self.assertTrue(body["stoppedRemoteControl"])
        self.assertIn(f"stop {path}", calls()[before:])
        self.assertIn(sid, chat.archived_sessions())
        self.assertIsNone(chat.rc_resume_session(ROOT / "myproject"))  # a restart doesn't continue (unarchive) it
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid,
                                                            "stopRemoteControl": "yes"})
        self.assertEqual((400, "bad_request"), (code, body["code"]))

    def test_archiving_the_newest_conversation_while_remote_control_runs_asks_first(self):
        self.clean_folder()
        older = self.conversation([{"type": "user", "message": {"role": "user", "content": "a"}}], age=100)
        newest = self.conversation([{"type": "user", "message": {"role": "user", "content": "rc"}}])
        RC_UP.touch()
        before = len(calls())
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": newest})
        self.assertEqual((409, "remote_control_session"), (code, body["code"]))
        # Remote Control (server mode) continued the newest one; an older one is archived without touching it.
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": older})
        self.assertEqual(200, code, body)
        self.assertNotIn("stoppedRemoteControl", body)
        self.assertFalse([c for c in calls()[before:] if c.startswith("stop")])

    def live_process(self, sid, *argv):
        """A live process that names `sid` in ~/.claude/sessions, as a running claude does."""
        p = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)", *argv])
        self.addCleanup(p.wait)
        self.addCleanup(p.kill)
        roster = HOME / ".claude" / "sessions"
        roster.mkdir(parents=True, exist_ok=True)
        f = roster / f"{p.pid}.json"
        f.write_text(json.dumps({"pid": p.pid, "sessionId": sid, "cwd": str(ROOT / "myproject"), "status": "idle"}))
        self.addCleanup(f.unlink, missing_ok=True)
        return p

    def test_archiving_a_conversation_open_in_a_terminal_says_so_and_leaves_it(self):
        self.clean_folder()
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "in a terminal"}}])
        self.live_process(sid)
        RC_UP.touch()  # Remote Control runs too, but the roster says who has this one
        before = len(calls())
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid})
        self.assertEqual(200, code, body)
        self.assertTrue(body["openInTerminal"])
        self.assertNotIn("stoppedRemoteControl", body)
        self.assertFalse([c for c in calls()[before:] if c.startswith("stop")])
        self.assertIn(sid, chat.archived_sessions())

    def test_a_roster_entry_of_remote_control_decides_even_for_an_older_conversation(self):
        self.clean_folder()
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "rc"}}], age=100)
        self.conversation([{"type": "user", "message": {"role": "user", "content": "newer, elsewhere"}}])
        self.live_process(sid, "--remote-control", "myproject")
        RC_UP.touch()
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid})
        self.assertEqual((409, "remote_control_session"), (code, body["code"]))
        RC_UP.unlink()  # its process is there, but Remote Control isn't running in the folder: nothing to stop
        code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": sid})
        self.assertEqual(200, code, body)
        self.assertNotIn("openInTerminal", body)

    ENDED = {"type": "system", "subtype": "informational", "uuid": "e1", "isMeta": False, "level": "warning",
             "content": "Remote Control disconnected — this session was ended or archived from another device or app "
                        "(code 4090)"}

    def test_a_conversation_the_claude_app_archived_is_archived_here_once(self):
        self.clean_folder()
        chat.CLOUD_ENDED_FILE.unlink(missing_ok=True)
        self.addCleanup(chat.CLOUD_ENDED_FILE.unlink, missing_ok=True)
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "from the phone"}},
                                 {"type": "assistant", "message": {"role": "assistant", "content": [
                                     {"type": "text", "text": "The word archived in a reply doesn't count."}]}}])
        other = self.conversation([{"type": "user", "message": {"role": "user", "content": "still going"}}], age=50)
        self.assertEqual({sid, other}, {s["session"] for s in self.sessions()})
        with open(chat.project_dir(ROOT / "myproject") / f"{sid}.jsonl", "a") as f:
            f.write(json.dumps(self.ENDED) + "\n")
        self.assertEqual([other], [s["session"] for s in self.sessions()])
        self.assertEqual([sid], [s["session"] for s in self.sessions(archived=True)])
        # Opened again in Benchyard, it stays open: that archive in the Claude app was already taken in.
        self.in_app()
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": sid})
        self.assertEqual(200, code, body)
        self.assertIn(sid, [s["session"] for s in self.sessions()])

    def test_a_message_after_the_claude_apps_archive_means_it_goes_on(self):
        self.clean_folder()
        chat.CLOUD_ENDED_FILE.unlink(missing_ok=True)
        self.addCleanup(chat.CLOUD_ENDED_FILE.unlink, missing_ok=True)
        sid = self.conversation([{"type": "user", "message": {"role": "user", "content": "a"}}, self.ENDED,
                                 {"type": "user", "message": {"role": "user", "content": "unarchived and used again"}}])
        self.assertIn(sid, [s["session"] for s in self.sessions()])

    def test_remote_control_lets_go_of_a_moved_conversation_the_claude_app_archived(self):
        chat.CLOUD_ENDED_FILE.unlink(missing_ok=True)
        self.addCleanup(chat.CLOUD_ENDED_FILE.unlink, missing_ok=True)
        sid = self.remote_conversation()
        self.post("/api/v1/sessions/remote_control", {"folder": "myproject", "session": sid})
        self.assertEqual(sid, chat.rc_resume_session(ROOT / "myproject"))
        with open(chat.project_dir(ROOT / "myproject") / f"{sid}.jsonl", "a") as f:
            f.write(json.dumps(self.ENDED) + "\n")
        before = len(calls())
        code, body = self.get("/api/v1/folders")
        self.assertEqual(200, code, body)
        self.assertIn(f"stop {(ROOT / 'myproject').resolve()}", calls()[before:])
        self.assertIsNone(chat.rc_resume_session(ROOT / "myproject"))
        self.assertIn(sid, chat.archived_sessions())

    def test_unknown_or_foreign_conversations_are_refused(self):
        self.in_app()
        for bad in (str(uuid.uuid4()), "../../etc/passwd", 7):
            code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": bad})
            self.assertEqual(404, code, bad)
            code, body = self.post("/api/v1/sessions/archive", {"folder": "myproject", "session": bad})
            self.assertEqual(404, code, bad)
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "session": str(uuid.uuid4()),
                                                      "new": True})
        self.assertEqual(400, code)
        code, body = self.get("/api/v1/sessions?folder=nope")
        self.assertEqual(400, code)

    # ------------------------------------------------------------------ permissions

    def answer_permission(self, allow):
        cid = self.start()
        self.send(cid, "permission please")
        evs = self.events_until(cid, lambda e: any(x["type"] == "permission" for x in e))
        ask = next(e for e in evs if e["type"] == "permission")
        self.assertEqual("Bash: ls", ask["summary"])
        code, body = self.post("/api/v1/chat/permission", {"chat": cid, "id": ask["id"], "allow": allow})
        self.assertEqual(200, code, body)
        code, body = self.post("/api/v1/chat/permission", {"chat": cid, "id": ask["id"], "allow": not allow})
        self.assertEqual(409, code)
        self.assertEqual("already_answered", body["code"])
        return self.events_until(cid, self.ended(), after=evs[-1]["seq"])

    def test_allow_once(self):
        evs = self.answer_permission(True)
        self.assertIn("Done, I ran the command.", [e.get("text") for e in evs])
        self.assertIn("tool", [e["type"] for e in evs])

    def test_deny(self):
        evs = self.answer_permission(False)
        self.assertIn("Okay, I did not run it.", [e.get("text") for e in evs])

    # ------------------------------------------------------------------ stop, crash

    def test_interrupt_stops_a_running_turn(self):
        cid = self.start()
        self.send(cid, "slow please")
        self.events_until(cid, lambda e: any(x["type"] == "user" for x in e))
        time.sleep(0.5)
        code, body = self.post("/api/v1/chat/interrupt", {"chat": cid})
        self.assertEqual(200, code, body)
        evs = self.events_until(cid, self.ended())
        end = next(e for e in evs if e["type"] == "turn_end")
        self.assertTrue(end["interrupted"])
        self.assertFalse(end["ok"])

    def argvs(self, mark):
        return [m for m in fake_log()[mark:] if m["kind"] == "argv"]

    def stop_while_helpers_run(self, **env):
        cid = self.start()
        self.restart_runner(cid, FAKE_CLAUDE_BG_SECONDS="6", FAKE_CLAUDE_SLOW_SECONDS="4", **env)
        self.send(cid, "background: run the tests")
        evs = self.events_until(cid, self.ended())
        mark = len(fake_log())
        self.send(cid, "slow please")
        evs += self.events_until(cid, lambda e: any(x["type"] == "user" for x in e), after=evs[-1]["seq"])
        time.sleep(0.5)
        code, body = self.post("/api/v1/chat/interrupt", {"chat": cid})
        self.assertEqual(200, code, body)
        evs += self.events_until(cid, lambda e: any(x["type"] == "turn_end" for x in e), after=evs[-1]["seq"])
        end = [e for e in evs if e["type"] == "turn_end"][-1]
        self.assertTrue(end["interrupted"])
        self.assertFalse(self.busy(cid))
        # The helper kept running in the same Claude and reports when it's done.
        evs += self.events_until(cid, lambda e: any(x["type"] == "turn_end" and x.get("woke") and
                                                    "all pass" in json.dumps(e) for x in e),
                                 after=evs[-1]["seq"], timeout=30)
        self.assertNotIn("idle", [e.get("state") for e in evs if e["type"] == "status"])
        self.assertEqual([1, 0], [e["count"] for e in evs if e["type"] == "background"])
        self.assertEqual([], self.argvs(mark))
        stops = [m["data"]["request"] for m in fake_log()[mark:] if m["kind"] == "stdin"
                 and m["data"].get("type") == "control_request" and m["data"]["request"]["subtype"] == "interrupt"]
        self.assertEqual([{"subtype": "interrupt", "cancel_queued": True, "spare_background_tasks": True}], stops)
        return cid, evs

    def test_stop_while_helpers_run_ends_the_turn_and_keeps_the_helpers(self):
        self.stop_while_helpers_run()

    def test_stop_that_claude_ignores_does_not_kill_running_helpers(self):
        cid, evs = self.stop_while_helpers_run(FAKE_CLAUDE_IGNORE_INTERRUPT="1")
        # Given up on after the grace time, not ended by killing Claude.
        stop = next(e for e in evs if e["type"] == "user" and e["text"] == "slow please")
        end = next(e for e in evs if e["type"] == "turn_end" and e["interrupted"])
        self.assertGreaterEqual(end["t"] - stop["t"], 2.5)
        self.send(cid, "still there?")
        more = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("You said: still there?", [e.get("text") for e in more])

    def test_stop_that_claude_ignores_with_no_helpers_ends_claude(self):
        cid = self.start()
        self.restart_runner(cid, FAKE_CLAUDE_IGNORE_INTERRUPT="1")
        self.send(cid, "slow please")
        self.events_until(cid, lambda e: any(x["type"] == "user" for x in e))
        time.sleep(0.5)
        self.post("/api/v1/chat/interrupt", {"chat": cid})
        evs = self.events_until(cid, lambda e: any(x.get("state") == "idle" for x in e))
        end = next(e for e in evs if e["type"] == "turn_end")
        self.assertTrue(end["interrupted"])
        self.assertFalse(self.busy(cid))

    def test_claude_crash_ends_the_turn_and_the_next_message_resumes(self):
        cid = self.start()
        self.send(cid, "crash now")
        evs = self.events_until(cid, self.ended())
        end = next(e for e in evs if e["type"] == "turn_end")
        self.assertFalse(end["ok"])
        self.assertIn("stopped unexpectedly", end["error"])
        self.send(cid, "still there?")
        evs = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("You said: still there?", [e.get("text") for e in evs])

    def test_idle_runner_exits_and_wakes_on_the_next_message(self):
        cid = self.start()
        d = chat.chat_dir(cid)
        chat.stop_runner(d)
        chat.ensure_runner(d, {**server.ENV, "CHAT_IDLE_SECONDS": "1"})
        deadline = time.time() + 15
        while chat.runner_state(d)["running"] and time.time() < deadline:
            time.sleep(0.2)
        self.assertFalse(chat.runner_state(d)["running"])
        self.send(cid, "wake up")
        evs = self.events_until(cid, self.ended())
        self.assertIn("asleep", [e.get("state") for e in evs])

    def test_a_runner_with_background_work_does_not_fall_asleep(self):
        cid = self.start()
        d = chat.chat_dir(cid)
        chat.stop_runner(d)
        chat.ensure_runner(d, {**server.ENV, "CHAT_IDLE_SECONDS": "1", "FAKE_CLAUDE_BG_SECONDS": "6"})
        self.send(cid, "background: run the tests")
        evs = self.events_until(cid, lambda e: any(x["type"] == "turn_end" and x.get("woke") for x in e), timeout=30)
        self.assertNotIn("asleep", [e.get("state") for e in evs])

    # ------------------------------------------------------------------ compaction

    def compacting_chat(self, **env):
        """A chat whose runner compacts past 5000 tokens at once when idle; the fake's conversation starts at 6000,
        so the first turn takes it over the threshold."""
        cid = self.start()
        d = chat.chat_dir(cid)
        chat.stop_runner(d)
        self.log_mark = len(fake_log())  # the fake's log is shared by all tests
        chat.ensure_runner(d, {**server.ENV, "CHAT_COMPACT_TOKENS": "5000", "CHAT_COMPACT_IDLE_SECONDS": "0",
                               "FAKE_CLAUDE_BASE_TOKENS": "6000", **env})
        return cid

    @staticmethod
    def compacted(evs):
        return any(e["type"] == "compact" and e["state"] in ("done", "failed") for e in evs)

    def compact_prompts(self):
        return [m["data"] for m in fake_log()[self.log_mark:] if m["kind"] == "stdin" and m["data"].get("type") == "user"
                and m["data"]["message"]["content"][0]["text"].startswith("/compact")]

    def test_a_long_chat_is_compacted_when_idle_and_turns_stay_in_step(self):
        cid = self.compacting_chat()
        self.send(cid, "hello")
        evs = self.events_until(cid, self.compacted)
        compact = [e for e in evs if e["type"] == "compact"]
        # running: what the last turn read; done: Claude Code's own count, which includes that turn's reply.
        self.assertEqual([{"state": "running", "before": 6000}, {"state": "done", "before": 7000, "after": 1200}],
                         [{k: v for k, v in e.items() if k not in ("seq", "t", "type")} for e in compact])
        end = next(e for e in evs if e["type"] == "turn_end")
        self.assertLess(end["seq"], compact[0]["seq"])
        # The compaction answers no message: no turn_end of its own, and nothing it printed shows as a reply.
        self.assertEqual(1, sum(1 for e in evs if e["type"] == "turn_end"))
        self.assertEqual(["You said: hello"], [e["text"] for e in evs if e["type"] == "assistant"])
        # Sent as a slash command on its own: a mode line in front would make it an ordinary message.
        prompt = self.compact_prompts()[-1]["message"]["content"][0]["text"]
        self.assertTrue(prompt.startswith("/compact Keep the decisions made, open branches and PRs"), prompt)
        # The next message gets its own reply and turn_end. The summary keeps the conversation above this low
        # threshold, but it must grow first: no compaction after every turn.
        self.send(cid, "still there?")
        more = self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.assertIn("You said: still there?", [e.get("text") for e in more])
        time.sleep(1)
        code, body = self.get(f"/api/v1/chat/events?chat={cid}&after={evs[-1]['seq']}")
        self.assertNotIn("compact", [e["type"] for e in body["events"]])
        self.assertEqual(1, len(self.compact_prompts()))

    def test_a_message_sent_while_compacting_waits_and_gets_its_own_turn(self):
        cid = self.compacting_chat(FAKE_CLAUDE_COMPACT_SECONDS="2")
        self.send(cid, "hello")
        evs = self.events_until(cid, lambda e: any(x["type"] == "compact" for x in e))
        code, body = self.get(f"/api/v1/chats?folder=myproject")
        self.assertTrue(next(c for c in body["chats"] if c["id"] == cid)["busy"])
        self.send(cid, "meanwhile")
        evs += self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        done = next(e for e in evs if e["type"] == "compact" and e["state"] == "done")
        reply = next(e for e in evs if e.get("text") == "You said: meanwhile")
        self.assertLess(done["seq"], reply["seq"])
        self.assertEqual(2, sum(1 for e in evs if e["type"] == "turn_end"))
        # Held back while compacting and handed to Claude right after, so the compaction's result can't be taken
        # for its answer.
        stdin = [m for m in fake_log()[self.log_mark:] if m["kind"] == "stdin" and m["data"].get("type") == "user"]
        texts = [m["data"]["message"]["content"][0]["text"] for m in stdin]
        compact_at = next(m["t"] for m, t in zip(stdin, texts) if t.startswith("/compact"))
        meanwhile_at = next(m["t"] for m, t in zip(stdin, texts) if t.endswith("meanwhile"))
        self.assertGreaterEqual(meanwhile_at - compact_at, 1.5)
        self.assertFalse(self.busy(cid))

    def test_stop_while_compacting_drops_the_waiting_message_and_lets_the_compaction_finish(self):
        cid = self.compacting_chat(FAKE_CLAUDE_COMPACT_SECONDS="2")
        self.send(cid, "hello")
        evs = self.events_until(cid, lambda e: any(x["type"] == "compact" for x in e))
        self.send(cid, "meanwhile")
        code, body = self.post("/api/v1/chat/interrupt", {"chat": cid})
        self.assertEqual((200, False), (code, body.get("busy")), body)
        evs += self.events_until(cid, self.compacted, after=evs[-1]["seq"])
        self.assertEqual("done", [e for e in evs if e["type"] == "compact"][-1]["state"])
        self.assertTrue([e for e in evs if e["type"] == "turn_end"][-1]["interrupted"])
        self.assertFalse(any(m["kind"] == "stdin" and m["data"].get("type") == "control_request"
                             for m in fake_log()[self.log_mark:]))
        self.assertFalse(any(m["kind"] == "stdin" and "meanwhile" in json.dumps(m["data"])
                             for m in fake_log()[self.log_mark:]))

    def test_compaction_waits_for_90_quiet_seconds_by_default(self):
        # Voice chats have 20-30 s gaps between messages: a 15 s wait started compactions mid-conversation.
        import chat_runner
        self.assertNotIn("CHAT_COMPACT_IDLE_SECONDS", os.environ)
        self.assertEqual(90, chat_runner.COMPACT_IDLE_SECONDS)

    def test_no_compaction_while_a_permission_question_is_open(self):
        cid = self.compacting_chat()
        self.send(cid, "hello")
        evs = self.events_until(cid, self.compacted)
        # Past the threshold again (the floor is measured by the next turn, then it has to grow by 2500).
        for text in ("one", "two", "three"):
            self.send(cid, text)
            evs += self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        self.send(cid, "permission please")
        evs += self.events_until(cid, lambda e: any(x["type"] == "permission" for x in e), after=evs[-1]["seq"])
        ask = evs[-1]
        time.sleep(1)
        self.assertEqual(1, len(self.compact_prompts()))
        self.post("/api/v1/chat/permission", {"chat": cid, "id": ask["id"], "allow": True})
        evs = self.events_until(cid, self.compacted, after=ask["seq"])
        end = next(e for e in evs if e["type"] == "turn_end")
        self.assertLess(end["seq"], next(e for e in evs if e["type"] == "compact")["seq"])
        self.assertEqual(2, len(self.compact_prompts()))

    def test_no_compaction_while_background_work_runs(self):
        cid = self.compacting_chat(FAKE_CLAUDE_BG_SECONDS="2")
        self.send(cid, "background: run the tests")
        evs = self.events_until(cid, self.compacted, timeout=30)
        woke = next(e for e in evs if e["type"] == "turn_end" and e.get("woke"))
        idle = next(e for e in evs if e["type"] == "background" and e["count"] == 0)
        first = next(e for e in evs if e["type"] == "compact")
        self.assertLess(idle["seq"], first["seq"])
        self.assertLess(woke["seq"], first["seq"])

    def test_compaction_waits_for_the_chat_to_be_quiet(self):
        cid = self.compacting_chat(CHAT_COMPACT_IDLE_SECONDS="2")
        self.send(cid, "hello")
        evs = self.events_until(cid, self.ended())
        self.send(cid, "and another")  # within the quiet time: the compaction waits for this turn
        evs += self.events_until(cid, self.compacted, after=evs[-1]["seq"])
        ends = [e for e in evs if e["type"] == "turn_end"]
        self.assertEqual(2, len(ends))
        running = next(e for e in evs if e["type"] == "compact")
        self.assertLess(ends[1]["seq"], running["seq"])
        self.assertGreaterEqual(running["t"] - ends[1]["t"], 1.5)

    def test_threshold_zero_never_compacts(self):
        cid = self.compacting_chat(CHAT_COMPACT_TOKENS="0")
        self.send(cid, "hello")
        evs = self.events_until(cid, self.ended())
        self.send(cid, "again")
        evs += self.events_until(cid, self.ended(), after=evs[-1]["seq"])
        time.sleep(1)
        code, body = self.get(f"/api/v1/chat/events?chat={cid}&after=0")
        self.assertNotIn("compact", [e["type"] for e in body["events"]])
        self.assertEqual([], self.compact_prompts())

    def test_a_failed_compaction_is_logged_and_not_retried_at_once(self):
        cid = self.compacting_chat(FAKE_CLAUDE_COMPACT_FAIL="1")
        self.send(cid, "hello")
        evs = self.events_until(cid, self.compacted)
        failed = evs[-1]
        self.assertEqual(("compact", "failed", 6000), (failed["type"], failed["state"], failed["before"]))
        self.assertIn("Not enough messages", failed["error"])
        self.assertEqual(1, sum(1 for e in evs if e["type"] == "turn_end"))
        self.send(cid, "still there?")
        more = self.events_until(cid, self.ended(), after=failed["seq"])
        self.assertIn("You said: still there?", [e.get("text") for e in more])
        time.sleep(1)
        self.assertEqual(1, len(self.compact_prompts()))

    def test_history_from_claudes_record_leaves_out_compaction_summaries(self):
        import chat_runner
        f = TMP / "compacted.jsonl"
        f.write_text("\n".join(json.dumps(e) for e in [
            {"type": "user", "uuid": "u1", "message": {"role": "user", "content": "first question"}},
            {"type": "assistant", "message": {"role": "assistant", "content": [{"type": "text", "text": "answer"}]}},
            {"type": "system", "subtype": "compact_boundary"},
            {"type": "user", "isCompactSummary": True, "isVisibleInTranscriptOnly": True,
             "message": {"role": "user", "content": "This session is being continued from a previous conversation."}},
            {"type": "user", "message": {"role": "user", "content": "<command-name>/compact</command-name>"}},
            {"type": "user", "uuid": "u2", "message": {"role": "user", "content": "next question"}},
        ]))
        users = [e["text"] for e in chat_runner.transcript_history(f) if e["type"] == "user"]
        self.assertEqual(["first question", "next question"], users)

    def test_usage_is_the_last_api_call_not_the_turns_sum(self):
        import chat_runner
        usage = {"input_tokens": 6, "cache_read_input_tokens": 64918, "cache_creation_input_tokens": 19470,
                 "iterations": [{"input_tokens": 2, "cache_read_input_tokens": 27582,
                                 "cache_creation_input_tokens": 6496}]}
        self.assertEqual(34080, chat_runner.result_context(usage))
        self.assertEqual(0, chat_runner.result_context({"input_tokens": 5}))
        self.assertEqual(0, chat_runner.context_tokens(None))

    # ------------------------------------------------------------------ files

    def upload(self, cid, data, name, chunk=40):
        uid = secrets.token_hex(16)
        off = 0
        body = None
        while off < len(data):
            part = data[off:off + chunk]
            code, body = self.agent.signed(
                "POST", f"/api/v1/upload?chat={cid}&upload={uid}&name={name}&offset={off}&total={len(data)}",
                secret=SECRET, raw=part)
            self.assertEqual(200, code, body)
            off += len(part)
        return uid, body

    def test_chunked_upload_resumes_and_attaches_an_image(self):
        cid = self.start()
        uid, body = self.upload(cid, PNG, "shot.png")
        self.assertEqual({"fileId": uid, "name": "shot.png", "size": len(PNG), "mime": "image/png"}, body["file"])
        code, again = self.agent.signed(
            "POST", f"/api/v1/upload?chat={cid}&upload={uid}&name=shot.png&offset=0&total={len(PNG)}",
            secret=SECRET, raw=PNG[:10])
        self.assertEqual(200, code)
        self.assertTrue(again["done"])
        self.send(cid, "look at this", files=[uid])
        evs = self.events_until(cid, self.ended())
        self.assertIn("You said: look at this (1 image)", [e.get("text") for e in evs])
        user = next(e for e in evs if e["type"] == "user")
        self.assertEqual("shot.png", user["files"][0]["name"])

    def test_upload_at_the_wrong_offset_says_what_arrived(self):
        cid = self.start()
        uid = secrets.token_hex(16)
        path = f"/api/v1/upload?chat={cid}&upload={uid}&name=a.bin&offset=0&total=20"
        self.assertEqual(200, self.agent.signed("POST", path, secret=SECRET, raw=b"x" * 10)[0])
        code, body = self.agent.signed("POST", path, secret=SECRET, raw=b"x" * 10)
        self.assertEqual(409, code)
        self.assertEqual({"code": "wrong_offset", "received": 10}, {k: body[k] for k in ("code", "received")})

    def test_audio_is_passed_as_a_path_like_the_cli(self):
        cid = self.start()
        uid, _ = self.upload(cid, b"RIFF" + b"\0" * 100, "memo.wav")
        self.send(cid, "transcribe this", files=[uid])
        self.events_until(cid, self.ended())
        sent = [e["data"] for e in fake_log() if e["kind"] == "stdin" and e["data"]["type"] == "user"][-1]
        text = sent["message"]["content"][0]["text"]
        self.assertIn(f"/files/{uid}/memo.wav (audio/", text)

    def test_unknown_file_id_is_refused(self):
        cid = self.start()
        code, body = self.post("/api/v1/chat/send", {"chat": cid, "id": uuid.uuid4().hex, "text": "x",
                                                     "files": ["0" * 32]})
        self.assertEqual(400, code)
        self.assertEqual("unknown_file", body["code"])

    def test_shared_file_downloads_whole_and_in_ranges(self):
        cid = self.start()
        self.send(cid, "share it")
        evs = self.events_until(cid, self.ended())
        f = next(e for e in evs if e["type"] == "file")
        self.assertEqual(("report.txt", "The report", 12), (f["name"], f["caption"], f["size"]))
        code, body = self.get(f"/api/v1/file?chat={cid}&file={f['fileId']}")
        self.assertEqual((200, "fake report\n"), (code, body))
        code, body = self.get(f"/api/v1/file?chat={cid}&file={f['fileId']}", headers={"Range": "bytes=5-"})
        self.assertEqual((206, "report\n"), (code, body))
        code, _ = self.get(f"/api/v1/file?chat={cid}&file={f['fileId']}", headers={"Range": "bytes=99-"})
        self.assertEqual(416, code)

    # ------------------------------------------------------------------ reactions

    def react(self, cid, seq, emoji):
        return self.post("/api/v1/chat/react", {"chat": cid, "seq": seq, "emoji": emoji})

    def said(self):
        """The text of the last message handed to Claude."""
        return [e["data"] for e in fake_log() if e["kind"] == "stdin"
                and e["data"]["type"] == "user"][-1]["message"]["content"][0]["text"]

    def turn(self, cid, text, after=0):
        """Sends text, waits for Claude's reply; returns (the reply's assistant event, last seq)."""
        self.send(cid, text)
        evs = self.events_until(cid, self.ended(), after=after)
        return next(e for e in evs if e["type"] == "assistant"), evs[-1]["seq"]

    def test_reactions_are_in_step_and_explained_to_claude(self):
        import chat_runner
        self.assertEqual(chat.REACTIONS, chat_runner.REACTIONS)
        self.assertEqual(("👍", "❤️", "✅", "😂", "🙏", "🚀", "👎"), chat.REACTIONS)
        self.assertIn("[Reaction]", chat_runner.SYSTEM_PROMPT)
        self.assertIn("only that quoted message", chat_runner.SYSTEM_PROMPT)
        self.assertIn("reactions", self.get("/api/v1/info")[1]["features"])

    def test_thumbs_up_on_the_latest_message_answers_claude(self):
        cid = self.start()
        reply, last = self.turn(cid, "should I deploy?")
        code, body = self.react(cid, reply["seq"], "👍")
        self.assertEqual(200, code, body)
        self.assertTrue(body["answer"])
        evs = self.events_until(cid, self.ended(), after=last)
        reaction = next(e for e in evs if e["type"] == "reaction")
        self.assertEqual((reply["seq"], "👍", True), (reaction["target"], reaction["emoji"], reaction["answer"]))
        user = next(e for e in evs if e["type"] == "user")
        expected = '[Reaction] 👍 on your message: "You said: should I deploy?"'
        self.assertEqual((expected, False, True, "👍", reply["seq"]),
                         (user["text"], user["voice"], user["reaction"], user["emoji"], user["target"]))
        self.assertLess(reaction["seq"], user["seq"])
        self.assertEqual("[Typed mode", self.said()[:11])
        self.assertTrue(self.said().endswith("\n\n" + expected))
        self.assertTrue(next(e for e in evs if e["type"] == "turn_end")["ok"])
        # The title stays the user's first words, not the reaction.
        self.assertEqual("should I deploy?", self.summary(cid)["title"])

    def test_other_reactions_wait_for_the_next_message(self):
        cid = self.start()
        reply, last = self.turn(cid, "hello")
        code, body = self.react(cid, reply["seq"], "✅")
        self.assertEqual(200, code, body)
        self.assertFalse(body["answer"])
        evs = self.events_until(cid, lambda e: any(x["type"] == "reaction" for x in e), after=last)
        self.assertFalse(next(e for e in evs if e["type"] == "reaction")["answer"])
        time.sleep(0.5)
        code, body = self.get(f"/api/v1/chat/events?chat={cid}&after={evs[-1]['seq']}&wait=0")
        self.assertEqual([], body["events"])  # no turn
        self.assertFalse(body["chat"]["busy"])
        sent = len([e for e in fake_log() if e["kind"] == "stdin"])
        _, last = self.turn(cid, "next one", after=evs[-1]["seq"])
        self.assertGreater(len([e for e in fake_log() if e["kind"] == "stdin"]), sent)
        self.assertIn('\n\n[Reactions since your last turn: ✅ on "You said: hello"]\n\nnext one', self.said())
        self.turn(cid, "and again", after=last)
        self.assertNotIn("[Reactions", self.said())

    def test_reactions_replace_and_remove(self):
        cid = self.start()
        reply, last = self.turn(cid, "hello")
        for emoji in ("❤️", "😂"):
            self.assertEqual(200, self.react(cid, reply["seq"], emoji)[0])
        reply2, last = self.turn(cid, "more", after=last)
        self.assertIn('[Reactions since your last turn: 😂 on "You said: hello"]', self.said())
        self.assertNotIn("❤️", self.said())
        self.assertEqual(200, self.react(cid, reply2["seq"], "🚀")[0])
        code, body = self.react(cid, reply2["seq"], None)
        self.assertEqual(200, code, body)
        evs = self.events_until(cid, lambda e: sum(x["type"] == "reaction" for x in e) >= 2, after=last)
        self.assertEqual([("🚀", reply2["seq"]), (None, reply2["seq"])],
                         [(e["emoji"], e["target"]) for e in evs if e["type"] == "reaction"])
        self.turn(cid, "last", after=last)
        self.assertNotIn("[Reactions", self.said())

    def test_pending_reactions_survive_the_runner_sleeping(self):
        cid = self.start()
        reply, last = self.turn(cid, "hello")
        self.assertEqual(200, self.react(cid, reply["seq"], "🙏")[0])
        self.assertEqual(200, self.post("/api/v1/chat/stop", {"chat": cid})[0])
        deadline = time.time() + 10
        while chat.runner_state(chat.chat_dir(cid))["running"] and time.time() < deadline:
            time.sleep(0.1)
        self.turn(cid, "back", after=last)
        self.assertIn('[Reactions since your last turn: 🙏 on "You said: hello"]', self.said())

    def test_thumbs_up_on_an_older_message_is_silent(self):
        cid = self.start()
        first, last = self.turn(cid, "one")
        _, last = self.turn(cid, "two", after=last)
        code, body = self.react(cid, first["seq"], "👍")
        self.assertEqual(200, code, body)
        self.assertFalse(body["answer"])
        time.sleep(0.5)
        code, body = self.get(f"/api/v1/chat/events?chat={cid}&after={last}&wait=0")
        self.assertEqual(["reaction"], [e["type"] for e in body["events"]])
        self.turn(cid, "three", after=last)
        self.assertIn('[Reactions since your last turn: 👍 on "You said: one"]', self.said())

    def test_thumbs_up_while_claude_works_is_silent(self):
        cid = self.start()
        reply, last = self.turn(cid, "hello")
        self.send(cid, "slow please")
        code, body = self.react(cid, reply["seq"], "👍")
        self.assertEqual(200, code, body)
        self.assertFalse(body["answer"])
        self.events_until(cid, self.ended(), after=last)

    def test_reaction_quotes_and_history_leave_out_the_reactions_line(self):
        import chat_runner
        self.assertEqual("Yes. Shall I go on?", chat_runner.quote("<spoken>Yes.</spoken>\n Shall I  go on?", 200))
        self.assertEqual("abcd…", chat_runner.quote("abcdefgh", 5))
        f = TMP / "transcript.jsonl"
        f.write_text(json.dumps({"type": "user", "uuid": "u1", "timestamp": "2026-01-01T00:00:00Z", "message": {
            "role": "user", "content": chat_runner.TYPED_LINE + '\n\n[Reactions since your last turn: ✅ on "x"]'
                                       "\n\nnext one"}}) + "\n")
        evs = chat_runner.transcript_history(f)
        self.assertEqual(["next one"], [e["text"] for e in evs if e["type"] == "user"])

    def test_bad_reactions_are_refused(self):
        cid = self.start()
        reply, last = self.turn(cid, "hello")
        user_seq = next(e for e in self.events_until(cid, self.ended()) if e["type"] == "user")["seq"]
        for body, status, code in [
                ({"chat": cid, "seq": reply["seq"], "emoji": "🤡"}, 400, "bad_request"),
                ({"chat": cid, "seq": reply["seq"], "emoji": "👍👍"}, 400, "bad_request"),
                ({"chat": cid, "seq": reply["seq"]}, 400, "bad_request"),
                ({"chat": cid, "seq": "1", "emoji": "👍"}, 400, "bad_request"),
                ({"chat": cid, "seq": True, "emoji": "👍"}, 400, "bad_request"),
                ({"chat": cid, "seq": user_seq, "emoji": "👍"}, 404, "unknown_message"),
                ({"chat": cid, "seq": 9999, "emoji": "👍"}, 404, "unknown_message"),
                ({"chat": "0" * 16, "seq": reply["seq"], "emoji": "👍"}, 404, "unknown_chat")]:
            got, resp = self.post("/api/v1/chat/react", body)
            self.assertEqual((status, code), (got, resp.get("code")), body)
        code, _ = self.agent.request("POST", "/api/v1/chat/react", {"chat": cid, "seq": reply["seq"], "emoji": "👍"})
        self.assertEqual(401, code)
        code, body = self.get(f"/api/v1/chat/events?chat={cid}&after={last}&wait=0")
        self.assertEqual([], body["events"])

    # ------------------------------------------------------------------ security

    def test_chat_endpoints_need_a_signature(self):
        for method, path in [("GET", "/api/v1/chats"), ("GET", "/api/v1/chat/events?chat=0&after=0"),
                             ("GET", "/api/v1/file?chat=0&file=0"), ("POST", "/api/v1/chat/send"),
                             ("POST", "/api/v1/mode"), ("POST", "/api/v1/upload?chat=0")]:
            code, _ = self.agent.request(method, path, {} if method == "POST" else None)
            self.assertEqual(401, code, path)

    def test_bad_ids_are_refused(self):
        for cid in ("../x", "ZZZZ", "0" * 16):
            code, body = self.get(f"/api/v1/chat/events?chat={cid}&after=0")
            self.assertIn(code, (400, 404))
            self.assertEqual("unknown_chat", body["code"])

    def test_info_lists_the_chat_feature(self):
        code, body = self.get("/api/v1/info")
        self.assertIn("chat", body["features"])
        self.assertIn("sessions", body["features"])
        self.assertIn("rename_session", body["features"])
        self.assertIn("auto_compact", body["features"])
        self.assertEqual({"ffmpeg", "whisper"}, set(body["capabilities"]))


if __name__ == "__main__":
    unittest.main()
