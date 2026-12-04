"""In-app chats end to end: the real agent, chat runner and MCP server, with tests/fake_claude.py as Claude."""
import json
import re
import secrets
import time
import unittest
import uuid

from helpers import HOME, ROOT, TMP, Running, calls, server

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

    def test_chat_needs_in_app_mode(self):
        code, body = self.post("/api/v1/chat/start", {"folder": "myproject"})
        self.assertEqual(409, code)
        self.assertEqual("not_in_app", body["code"])

    def test_back_to_remote_control_stops_chats_and_starts_rc(self):
        cid = self.start()
        self.send(cid, "hello")
        self.events_until(cid, self.ended())
        code, body = self.post("/api/v1/mode", {"folder": "myproject", "mode": "rc"})
        self.assertEqual(200, code, body)
        self.assertEqual("rc", body["status"]["mode"])
        self.assertIn(f"start {ROOT / 'myproject'}", calls())
        self.assertFalse(chat.runner_state(chat.chat_dir(cid))["running"])
        code, body = self.post("/api/v1/chat/send", {"chat": cid, "id": uuid.uuid4().hex, "text": "x"})
        self.assertEqual(409, code)
        self.assertEqual("not_in_app", body["code"])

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
        for never in ("--permission-mode", "--model", "--effort", "--dangerously-skip-permissions"):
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

    def test_mode_can_switch_every_message(self):
        cid = self.start()
        self.send(cid, "one", voice=True)
        self.events_until(cid, self.ended())
        self.send(cid, "two")
        evs = self.events_until(cid, self.ended(2))
        replies = [e["text"] for e in evs if e["type"] == "assistant"]
        self.assertEqual(["<spoken>Yes, I can hear you.</spoken> You said: one", "You said: two"], replies)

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
        self.assertEqual({"ffmpeg", "whisper"}, set(body["capabilities"]))


if __name__ == "__main__":
    unittest.main()
