"""Session states from fake ~/.claude rosters and transcript tails (no real ~/.claude, no real processes)."""
import json
import tempfile
import unittest
from pathlib import Path

import helpers  # noqa: F401  (puts rc-web on sys.path)
import session_watch as sw

CWD = "/home/u/repos/myproject"
ALIVE = {100, 101, 102, 103, 104, 105, 106}


def alive(pid):
    return pid in ALIVE


def line(**o):
    return json.dumps(o)


def assistant(*blocks):
    return line(type="assistant", message={"content": list(blocks)})


def text(t):
    return {"type": "text", "text": t}


def tool(i, name, **inp):
    return {"type": "tool_use", "id": i, "name": name, "input": inp}


class Fake:
    def __init__(self):
        self.root = Path(tempfile.mkdtemp()) / "claude"
        (self.root / "sessions").mkdir(parents=True)

    def session(self, pid, sid, status=None, waiting=None, transcript=None, cwd=CWD, updated=1700000000000, **extra):
        d = {"pid": pid, "sessionId": sid, "cwd": cwd, "name": extra.pop("name", None),
             "status": status, "waitingFor": waiting, "statusUpdatedAt": updated, **extra}
        (self.root / "sessions" / f"{pid}.json").write_text(json.dumps({k: v for k, v in d.items() if v is not None}))
        if transcript is not None:
            p = self.root / "projects" / sw.encode_cwd(cwd) / f"{sid}.jsonl"
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text("\n".join(transcript) + "\n")

    def watch(self):
        return {s["sessionId"]: s for s in sw.watch([self.root], alive=alive)}


class StateTest(unittest.TestCase):
    def setUp(self):
        self.f = Fake()

    def test_permission_prompt_needs_you_with_the_pending_tool(self):
        self.f.session(100, "perm", "waiting", "permission prompt",
                       [assistant(tool("t1", "Bash", command="rm -rf build"))])
        s = self.f.watch()["perm"]
        self.assertEqual(("needs_you", "permission"), (s["state"], s["reason"]))
        self.assertEqual("Bash: rm -rf build", s["question"])
        self.assertEqual(1700000000, s["waitingSince"])

    def test_a_finished_tool_is_not_pending(self):
        self.f.session(100, "p", "waiting", "dialog open", [
            assistant(tool("t1", "Bash", command="ls")),
            line(type="user", message={"content": [{"type": "tool_result", "tool_use_id": "t1"}]}),
            assistant(text("Done listing."))])
        self.assertEqual("Done listing.", self.f.watch()["p"]["question"])

    def test_ask_user_question_is_a_question_with_its_text(self):
        self.f.session(100, "ask", "idle", None, [assistant(tool("t1", "AskUserQuestion", questions=[
            {"question": "Postgres or SQLite?", "options": []}]))])
        s = self.f.watch()["ask"]
        self.assertEqual(("needs_you", "question", "Postgres or SQLite?"), (s["state"], s["reason"], s["question"]))

    def test_waiting_status_while_asking_reports_question(self):
        self.f.session(100, "ask", "waiting", "input needed", [assistant(tool("t1", "ExitPlanMode", plan="Step 1"))])
        s = self.f.watch()["ask"]
        self.assertEqual(("needs_you", "question", "Step 1"), (s["state"], s["reason"], s["question"]))

    def test_idle_session_ending_in_a_question_needs_you(self):
        self.f.session(100, "q", "idle", None, [assistant(text("Done. Shall I open a PR?"))])
        s = self.f.watch()["q"]
        self.assertEqual(("needs_you", "question", "Done. Shall I open a PR?"), (s["state"], s["reason"], s["question"]))
        self.assertIsNotNone(s["waitingSince"])

    def test_a_url_query_mark_is_not_a_question(self):
        self.f.session(100, "u", "idle", None, [assistant(text("Limit hit: https://example.com/usage?from=cli"))])
        self.assertEqual("idle", self.f.watch()["u"]["state"])

    def test_waiting_without_a_reason_is_input(self):
        self.f.session(100, "w", "waiting", None, [assistant(text("hi"))])
        s = self.f.watch()["w"]
        self.assertEqual(("needs_you", "input"), (s["state"], s["reason"]))

    def test_busy_is_working_even_if_it_ended_on_a_question(self):
        self.f.session(100, "b", "busy", None, [assistant(text("Want me to continue?"))])
        s = self.f.watch()["b"]
        self.assertEqual(("working", None, None), (s["state"], s["reason"], s["question"]))

    def test_idle_statement_is_idle(self):
        self.f.session(100, "i", "idle", None, [assistant(text("All done."))])
        self.assertEqual("idle", self.f.watch()["i"]["state"])

    def test_dead_process_is_gone(self):
        self.f.session(999, "g", "waiting", "permission prompt", [assistant(text("x?"))])
        s = self.f.watch()["g"]
        self.assertEqual(("gone", None, None, None), (s["state"], s["reason"], s["question"], s["waitingSince"]))

    def test_two_processes_one_conversation_is_one_entry(self):
        self.f.session(100, "same", "idle", None, [assistant(text("ok"))])
        self.f.session(999, "same", "idle")
        self.assertEqual(1, len(sw.watch([self.f.root], alive=alive)))

    def test_needs_you_sorts_first_longest_waiting_first(self):
        self.f.session(100, "idle", "idle", None, [assistant(text("ok"))])
        self.f.session(101, "new", "waiting", "permission", [assistant(tool("a", "Bash", command="x"))], updated=2000000)
        self.f.session(102, "old", "waiting", "permission", [assistant(tool("b", "Bash", command="y"))], updated=1000000)
        self.assertEqual(["old", "new", "idle"], [s["sessionId"] for s in sw.watch([self.f.root], alive=alive)])


class RobustnessTest(unittest.TestCase):
    def setUp(self):
        self.f = Fake()

    def test_garbage_roster_files_are_skipped(self):
        (self.f.root / "sessions" / "a.json").write_text("{not json")
        (self.f.root / "sessions" / "b.json").write_text("[1]")
        (self.f.root / "sessions" / "c.json").write_text(json.dumps({"pid": 100, "sessionId": "../evil", "cwd": CWD}))
        (self.f.root / "sessions" / "d.json").write_text(json.dumps({"pid": "x", "sessionId": "s", "cwd": CWD}))
        self.assertEqual([], sw.watch([self.f.root], alive=alive))

    def test_missing_roots_are_fine(self):
        self.assertEqual([], sw.watch([Path(tempfile.mkdtemp()) / "none"], alive=alive))

    def test_pid_alive_rejects_group_pids(self):
        for bad in (0, -1, None, "1", True):
            self.assertFalse(sw.pid_alive(bad))

    def test_only_the_tail_of_a_big_transcript_is_read(self):
        filler = line(type="user", message={"content": [{"type": "text", "text": "x" * 1000}]})
        lines = [assistant(text("Old question?"))] + [filler] * 400 + [assistant(text("Fine."))]
        self.f.session(100, "big", "idle", None, lines)
        p = self.f.root / "projects" / sw.encode_cwd(CWD) / "big.jsonl"
        self.assertGreater(p.stat().st_size, 4 * sw.TAIL_BYTES)
        self.assertEqual("idle", self.f.watch()["big"]["state"])

    def test_torn_last_line_and_odd_shapes_do_not_raise(self):
        self.f.session(100, "odd", "idle", None, [
            line(type="assistant", message={"content": "str"}), line(type="assistant", message=5),
            assistant({"type": "text", "text": 7}, "junk", {"type": "tool_use", "name": 3}),
            '{"type": "assistant", "mess'])
        self.assertEqual("idle", self.f.watch()["odd"]["state"])

    def test_question_text_is_clipped_to_one_line(self):
        self.f.session(100, "long", "waiting", "permission", [assistant(tool("t", "Bash", command="a\n" + "b" * 2000))])
        q = self.f.watch()["long"]["question"]
        self.assertLessEqual(len(q), sw.MAX_TEXT)
        self.assertNotIn("\n", q)

    def test_transcript_in_another_root_is_found(self):
        other = Fake()
        other.session(100, "x", "waiting", "permission", None)
        p = self.f.root / "projects" / sw.encode_cwd(CWD) / "x.jsonl"
        p.parent.mkdir(parents=True)
        p.write_text(assistant(tool("t", "Bash", command="ls")) + "\n")
        got = {s["sessionId"]: s for s in sw.watch([other.root, self.f.root], alive=alive)}
        self.assertEqual("Bash: ls", got["x"]["question"])


class ApiTest(unittest.TestCase):
    def test_sessions_state_maps_folders_and_hides_paths(self):
        import server
        f = Fake()
        mine = str(helpers.ROOT / "myproject" / "sub")
        f.session(100, "a", "waiting", "permission", [assistant(tool("t", "Bash", command="ls"))], cwd=mine)
        f.session(101, "b", "idle", None, [assistant(text("ok"))], cwd="/elsewhere/proj")
        orig = sw.watch
        sw.watch = lambda: orig([f.root], alive=alive)
        try:
            code, body = server.sessions_state()
        finally:
            sw.watch = orig
        self.assertEqual(200, code)
        by = {s["sessionId"]: s for s in body["sessions"]}
        self.assertEqual("myproject", by["a"]["folder"])
        self.assertIsNone(by["b"]["folder"])
        self.assertEqual("proj", by["b"]["name"])
        self.assertNotIn("cwd", by["a"])
        self.assertEqual({"sessionId", "name", "state", "reason", "question", "waitingSince", "folder"}, set(by["a"]))

    def test_route_needs_a_signature_and_answers_when_signed(self):
        agent = helpers.Running()
        try:
            agent.store.add("Pixel-test", "ab" * 32)
            self.assertEqual(401, agent.request("GET", "/api/v1/sessions/state")[0])
            code, body = agent.signed("GET", "/api/v1/sessions/state", secret="ab" * 32)
            self.assertEqual(200, code)
            self.assertIsInstance(body["sessions"], list)
            # Clients poll it only when info advertises it.
            self.assertIn("session_state", agent.signed("GET", "/api/v1/info", secret="ab" * 32)[1]["features"])
        finally:
            agent.close()



class HoldersTest(unittest.TestCase):
    """Who has a conversation open: Remote Control (itself or a child of its server), the app's -p chats, a terminal."""

    def test_kinds_from_live_roster_processes(self):
        f = Fake()
        f.session(100, "rc-repl")       # claude --resume X --remote-control
        f.session(101, "rc-child")      # a session its `claude remote-control` server spawned
        f.session(102, "terminal")      # someone's claude in a terminal
        f.session(103, "app-chat")      # the agent's own claude -p
        f.session(999, "ended")         # not alive
        argv = {100: [b"claude", b"--resume", b"x", b"--remote-control", b"myproject"],
                101: [b"claude", b"--sdk-url", b"x"], 90: [b"claude", b"remote-control", b"--name", b"myproject"],
                102: [b"claude"], 103: [b"claude", b"-p", b"--input-format", b"stream-json"]}
        parents = {101: 90, 90: 1, 102: 80, 80: 1, 100: 1}

        def holders(sid):
            return sw.holders(sid, [f.root], alive=alive, cmdline=lambda p: argv.get(p, []),
                              ppid=lambda p: parents.get(p))

        self.assertEqual({"remote_control"}, holders("rc-repl"))
        self.assertEqual({"remote_control"}, holders("rc-child"))
        self.assertEqual({"terminal"}, holders("terminal"))
        self.assertEqual({"print"}, holders("app-chat"))
        self.assertEqual(set(), holders("ended"))
        self.assertEqual(set(), holders("nobody"))

    def test_a_parent_loop_ends(self):
        f = Fake()
        f.session(104, "loop")
        self.assertEqual({"terminal"}, sw.holders("loop", [f.root], alive=alive, cmdline=lambda p: [b"claude"],
                                                  ppid=lambda p: 105 if p == 104 else 104))


if __name__ == "__main__":
    unittest.main()
