"""Chats left on older code by an agent update: their runners move to the current code once idle, never mid-work."""
import json
import shutil
import time
import unittest
import uuid
from unittest import mock

from helpers import AGENT, HOME, ROOT, TMP, Running, server

import chat

SECRET = "cd" * 32


def trust(*names):
    (HOME / ".claude.json").write_text(json.dumps(
        {"projects": {str((ROOT / n).resolve()): {"hasTrustDialogAccepted": True} for n in names}}))


def fake_log():
    try:
        return [json.loads(line) for line in (TMP / "fake-claude.log").read_text().splitlines()]
    except OSError:
        return []


def old_code(version="0.0.1", legacy=False, drop_ops=()):
    """A copy of rc-web as an older release left it: another VERSION next to it; `legacy`: from before runners
    reported their version, queue and background tasks; `drop_ops`: ops that release didn't know yet."""
    root = TMP / f"old-{uuid.uuid4().hex[:8]}"
    shutil.copytree(AGENT / "rc-web", root / "rc-web", ignore=shutil.ignore_patterns("__pycache__"))
    (root / "VERSION").write_text(version + "\n")
    src = root / "rc-web" / "chat_runner.py"
    code = src.read_text()
    if legacy:
        for new in ('"version": RUNNER_VERSION,', '"queued": len(self.queue), "background": self.background',
                    '"code": "unknown_op", '):
            assert new in code, new
            code = code.replace(new, "")
    for op in drop_ops:
        assert f'if op == "{op}":' in code
        code = code.replace(f'if op == "{op}":', f'if op == "{op}-not-yet":')
    src.write_text(code)
    return root / "rc-web"


class StaleRunnerTest(unittest.TestCase):
    def setUp(self):
        trust("myproject")
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)
        self.every = chat.REFRESH_EVERY
        chat.REFRESH_EVERY = 0.2

    def tearDown(self):
        chat.REFRESH_EVERY = self.every
        for _, m in chat.all_chats():
            chat.delete_chat(m["id"])
        chat.set_in_app(ROOT / "myproject", False)
        (HOME / ".claude.json").unlink(missing_ok=True)
        shutil.rmtree(HOME / ".claude" / "projects", ignore_errors=True)
        self.agent.close()

    # ------------------------------------------------------------------ helpers

    def post(self, path, body):
        return self.agent.signed("POST", path, body, secret=SECRET)

    def get(self, path):
        return self.agent.signed("GET", path, secret=SECRET)

    def start(self):
        code, body = self.post("/api/v1/mode", {"folder": "myproject", "mode": "app"})
        self.assertEqual(200, code, body)
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject", "new": True})
        self.assertEqual(200, code, body)
        return body["chat"]["id"]

    def send(self, cid, text):
        code, body = self.post("/api/v1/chat/send", {"chat": cid, "id": uuid.uuid4().hex, "text": text,
                                                     "voice": False, "files": []})
        self.assertEqual(200, code, body)
        return body

    def all_events(self, cid):
        code, body = self.get(f"/api/v1/chat/events?chat={cid}&after=0&wait=0")
        self.assertEqual(200, code, body)
        return body["events"]

    def wait_events(self, cid, pred, timeout=30):
        deadline = time.time() + timeout
        while time.time() < deadline:
            evs = self.all_events(cid)
            if pred(evs):
                return evs
            time.sleep(0.1)
        self.fail(f"timed out; events: {self.all_events(cid)}")

    @staticmethod
    def ends(evs):
        return [e for e in evs if e["type"] == "turn_end"]

    @staticmethod
    def updated(evs):
        return [e for e in evs if e["type"] == "status" and e.get("state") == "updated"]

    def run_old(self, cid, here, env=None):
        """The chat's runner as the older release started it (before the agent updated)."""
        d = chat.chat_dir(cid)
        chat.stop_runner(d)
        self.assertTrue(chat._lock_free(d))
        with mock.patch.object(chat, "HERE", here), chat._spawn_lock:
            chat._spawn(d, env or server.ENV)
        info = chat.runner_info(d)
        self.assertNotEqual(chat.AGENT_VERSION, info.get("version"))
        return d, info["pid"]

    def direct(self, d, text):
        """A message the old runner took before the update (straight to its socket, as the old agent did)."""
        r = chat.call(d, {"op": "send", "id": uuid.uuid4().hex, "text": text, "voice": False, "files": []})
        self.assertTrue(r.get("ok"), r)

    def claude_argv(self):
        return [e["data"] for e in fake_log() if e["kind"] == "argv"]

    # ------------------------------------------------------------------ tests

    def test_an_idle_runner_on_older_code_is_restarted_and_the_conversation_carries_on(self):
        cid = self.start()
        self.send(cid, "hello")
        self.wait_events(cid, lambda evs: len(self.ends(evs)) == 1)
        d, old_pid = self.run_old(cid, old_code(legacy=True))
        session = chat.read_meta(d)["sessionId"]
        before = len(self.claude_argv())

        self.send(cid, "and again")  # the next request moves the chat to the current code first
        evs = self.wait_events(cid, lambda evs: len(self.ends(evs)) == 2)
        info = chat.runner_info(d)
        self.assertEqual(chat.AGENT_VERSION, info["version"])
        self.assertNotEqual(old_pid, info["pid"])
        up = self.updated(evs)
        self.assertEqual(1, len(up), evs)
        self.assertEqual(chat.AGENT_VERSION, up[0]["version"])
        self.assertNotIn("from", up[0])  # that runner never said its version
        user = [e for e in evs if e["type"] == "user"][-1]
        self.assertGreater(user["seq"], up[0]["seq"])  # the message went to the new runner
        self.assertTrue(self.ends(evs)[-1]["ok"])
        self.assertEqual("You said: and again", [e for e in evs if e["type"] == "assistant"][-1]["text"])
        argv = self.claude_argv()[before:]
        self.assertEqual(1, len(argv))
        self.assertIn("--resume", argv[0])
        self.assertEqual(session, argv[0][argv[0].index("--resume") + 1])

    def test_the_agent_starting_moves_idle_chats_to_its_code(self):
        cid = self.start()
        d, old_pid = self.run_old(cid, old_code("0.0.1"))
        chat.refresh_all(server.ENV)
        info = chat.runner_info(d)
        self.assertEqual(chat.AGENT_VERSION, info["version"])
        self.assertNotEqual(old_pid, info["pid"])
        self.assertEqual("0.0.1", self.updated(self.all_events(cid))[0]["from"])

    def test_a_busy_runner_is_not_killed_mid_turn_and_moves_once_done(self):
        cid = self.start()
        d, old_pid = self.run_old(cid, old_code("0.0.1"), {**server.ENV, "FAKE_CLAUDE_SLOW_SECONDS": "2"})
        self.direct(d, "something slow")
        self.wait_events(cid, lambda evs: any(e["type"] == "status" and e.get("state") == "starting" for e in evs))

        self.send(cid, "hello")  # taken by the old runner, queued after the slow turn
        self.assertEqual(old_pid, chat.runner_info(d)["pid"])
        evs = self.wait_events(cid, lambda evs: self.updated(evs))
        ends = self.ends(evs)
        self.assertEqual(2, len(ends), evs)
        self.assertTrue(all(e["ok"] and not e["interrupted"] for e in ends), ends)
        self.assertIn("Done slowly.", [e.get("text") for e in evs])
        self.assertGreater(self.updated(evs)[0]["seq"], ends[-1]["seq"])
        self.assertNotEqual(old_pid, chat.runner_info(d)["pid"])
        self.send(cid, "after the update")
        evs = self.wait_events(cid, lambda evs: len(self.ends(evs)) == 3)
        self.assertEqual("You said: after the update", [e for e in evs if e["type"] == "assistant"][-1]["text"])

    def test_background_work_keeps_the_old_runner_until_it_is_done(self):
        cid = self.start()
        # Legacy: its ping says nothing about background tasks, so the event log has to tell.
        d, old_pid = self.run_old(cid, old_code(legacy=True), {**server.ENV, "FAKE_CLAUDE_BG_SECONDS": "2"})
        self.direct(d, "run it in the background")
        self.wait_events(cid, lambda evs: len(self.ends(evs)) == 1)
        # The helper's `background` event can land just before or just after the turn_end (the fake starts it on
        # its own thread), and a fresh one counts as "maybe in a turn": only the task count is certain here.
        self.assertEqual(1, chat._log_quiet(d)[1])
        self.assertFalse(chat.refresh_runner(d, server.ENV))
        self.assertEqual(old_pid, chat.runner_info(d)["pid"])
        evs = self.wait_events(cid, lambda evs: self.updated(evs))
        woke = [e for e in self.ends(evs) if e.get("woke")]
        self.assertEqual(1, len(woke), evs)
        self.assertTrue(woke[0]["ok"])
        stopped = [e for e in evs if e["type"] == "status" and e.get("state") == "stopped"]
        self.assertGreater(stopped[-1]["seq"], woke[0]["seq"])  # never stopped while the helper ran
        self.assertNotEqual(old_pid, chat.runner_info(d)["pid"])

    def test_an_op_the_old_runner_does_not_know_waits_for_it_then_works(self):
        cid = self.start()
        self.send(cid, "hello")
        evs = self.wait_events(cid, lambda evs: len(self.ends(evs)) == 1)
        target = [e for e in evs if e["type"] == "assistant"][-1]["seq"]
        d, old_pid = self.run_old(cid, old_code(legacy=True, drop_ops=("react",)),
                                  {**server.ENV, "FAKE_CLAUDE_SLOW_SECONDS": "2"})
        self.direct(d, "something slow")
        self.wait_events(cid, lambda evs: any(e["type"] == "status" and e.get("state") == "starting" for e in evs))
        code, body = self.post("/api/v1/chat/react", {"chat": cid, "seq": target, "emoji": "❤️"})
        self.assertEqual(409, code, body)
        self.assertEqual("runner_outdated", body["code"])
        self.assertEqual(chat.OUTDATED, body["error"])
        self.assertNotIn("unknown op", json.dumps(body))
        self.wait_events(cid, lambda evs: self.updated(evs))
        code, body = self.post("/api/v1/chat/react", {"chat": cid, "seq": target, "emoji": "❤️"})
        self.assertEqual(200, code, body)

    def test_an_unknown_op_from_an_idle_runner_restarts_it_and_is_tried_once_more(self):
        cid = self.start()
        self.send(cid, "hello")
        evs = self.wait_events(cid, lambda evs: len(self.ends(evs)) == 1)
        target = [e for e in evs if e["type"] == "assistant"][-1]["seq"]
        # Same version, yet it doesn't know the op (a runner from a build of this version without it).
        d, old_pid = self.run_old(cid, old_code(chat.AGENT_VERSION + "-dev", drop_ops=("react",)))
        with mock.patch.object(chat, "ensure_runner", lambda d, env: None):  # skip the version check up front
            r = chat._op(d, {"op": "react", "seq": target, "emoji": "👍"}, server.ENV)
        self.assertTrue(r["ok"], r)
        self.assertNotEqual(old_pid, chat.runner_info(d)["pid"])

    def test_a_runner_on_this_code_is_left_alone(self):
        cid = self.start()
        d = chat.chat_dir(cid)
        pid = chat.runner_info(d)["pid"]
        self.assertTrue(chat.refresh_runner(d, server.ENV))
        self.send(cid, "hello")
        self.wait_events(cid, lambda evs: len(self.ends(evs)) == 1)
        self.assertEqual(pid, chat.runner_info(d)["pid"])
        self.assertFalse(self.updated(self.all_events(cid)))


if __name__ == "__main__":
    unittest.main()
