"""Usage windows from fixture transcripts, with a fixed clock."""
import json
import os
import tempfile
import unittest
from datetime import datetime, timezone
from pathlib import Path

import helpers  # noqa: F401  (puts rc-web on sys.path)
import usage
from helpers import Running

NOW = datetime(2024, 3, 10, 15, 30, tzinfo=timezone.utc).timestamp()
H = 3600


def iso(offset_seconds):
    return datetime.fromtimestamp(NOW + offset_seconds, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")


def line(offset, out=100, cwd="/home/someone/repos/myproject", mid=None, cache_read=0, inp=1):
    mid = mid or f"msg_{offset}_{out}"
    return json.dumps({"type": "assistant", "cwd": cwd, "timestamp": iso(offset), "requestId": "req_" + mid,
                       "message": {"id": mid, "role": "assistant", "usage": {
                           "input_tokens": inp, "output_tokens": out, "cache_read_input_tokens": cache_read,
                           "cache_creation_input_tokens": 0}}}) + "\n"


class UsageTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp()) / "projects"
        self.clock = [NOW]
        self.scanner = usage.UsageScanner(self.root, home="/home/someone", clock=lambda: self.clock[0])

    def write(self, rel, *lines, mode="w", age=0):
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        with open(p, mode) as f:
            f.write("".join(lines))
        t = NOW - age
        os.utime(p, (t, t))
        return p

    def test_no_transcripts_is_not_a_confident_zero(self):
        out = self.scanner.snapshot()
        self.assertFalse(out["measured"])
        self.assertFalse(out["fiveHour"]["active"])
        self.assertIsNone(out["fiveHour"]["resetsAt"])
        self.assertIsNone(out["sevenDay"]["resetsAt"])

    def test_windows_totals_and_reset_times(self):
        self.write("-p/s1.jsonl",
                   line(-3 * H - 600, 10),            # 12:20 -> starts the block at 12:00
                   line(-30 * 60, 20, cache_read=500),
                   line(-6 * 24 * H, 1000),            # inside 7 days, outside the 5 hour block
                   line(-8 * 24 * H, 9999))            # too old
        out = self.scanner.snapshot()
        five, week = out["fiveHour"], out["sevenDay"]
        self.assertTrue(five["active"])
        self.assertEqual(NOW - 3.5 * H, five["startedAt"])          # 12:00
        self.assertEqual(NOW + 1.5 * H, five["resetsAt"])           # 17:00
        self.assertEqual({"input": 2, "output": 30, "cacheRead": 500, "cacheCreation": 0, "total": 532},
                         five["tokens"])
        self.assertEqual(532 + 1001, week["tokens"]["total"])
        self.assertEqual(int(NOW - 6 * 24 * H + 7 * 24 * H), week["resetsAt"])

    def test_an_expired_block_is_inactive(self):
        self.write("-p/s1.jsonl", line(-9 * H, 10))
        out = self.scanner.snapshot()
        self.assertFalse(out["fiveHour"]["active"])
        self.assertEqual(0, out["fiveHour"]["tokens"]["total"])
        self.assertEqual(11, out["sevenDay"]["tokens"]["total"])

    def test_who_spent_it_by_session_and_folder_names_only(self):
        self.write("-a/s1.jsonl", line(-H, 100, cwd="/home/someone/repos/myproject"))
        self.write("-a/s1/subagents/agent-x.jsonl", line(-H + 5, 50, cwd="/home/someone/repos/myproject"))
        self.write("-b/s2.jsonl", line(-H + 9, 10, cwd="/home/someone/repos/other/.claude/worktrees/wt1"))
        self.write("-c/s3.jsonl", line(-H + 11, 5, cwd="/home/someone"))
        out = self.scanner.snapshot()
        folders = {f["name"]: f["sevenDayTokens"] for f in out["folders"]}
        self.assertEqual({"myproject": 152, "other": 11, "~": 6}, folders)
        self.assertEqual("myproject", out["folders"][0]["name"])      # biggest first
        sessions = {s["session"]: s for s in out["sessions"]}
        self.assertEqual(152, sessions["s1"]["sevenDayTokens"])       # subagent counts toward its session
        self.assertNotIn("/home", json.dumps(out))

    def test_duplicate_message_lines_and_hardlinked_copies_count_once(self):
        a = self.write("-a/s1.jsonl", line(-H, 100, mid="m1"), line(-H, 100, mid="m1"))
        (self.root / "-a" / "s1-copy.jsonl").hardlink_to(a)
        self.write("-a/s2.jsonl", line(-H, 100, mid="m1"))              # resumed session copied the history
        self.assertEqual(101, self.scanner.snapshot()["sevenDay"]["tokens"]["total"])

    def test_later_scans_read_only_appended_bytes_and_wait_for_whole_lines(self):
        p = self.write("-a/s1.jsonl", line(-H, 100))
        self.assertEqual(101, self.scanner.snapshot()["sevenDay"]["tokens"]["total"])
        self.clock[0] += usage.CACHE_SECONDS - 1
        self.write("-a/s1.jsonl", line(-60, 50), mode="a")
        self.assertEqual(101, self.scanner.snapshot()["sevenDay"]["tokens"]["total"])   # still cached
        self.clock[0] += 2
        half = line(-30, 7)
        with open(p, "a") as f:
            f.write(half[:20])                                                          # being written
        self.assertEqual(152, self.scanner.snapshot()["sevenDay"]["tokens"]["total"])
        offset = next(iter(self.scanner._files.values())).offset
        self.assertEqual(p.stat().st_size - 20, offset)
        self.clock[0] += usage.CACHE_SECONDS
        with open(p, "a") as f:
            f.write(half[20:])
        self.assertEqual(160, self.scanner.snapshot()["sevenDay"]["tokens"]["total"])

    def test_garbage_lines_and_old_files_are_ignored(self):
        self.write("-a/s1.jsonl", "not json \"output_tokens\"\n", '{"message": 5, "output_tokens": 1}\n',
                   line(-H, 4))
        old = self.write("-a/old.jsonl", line(-H, 1000), age=9 * 24 * H)
        out = self.scanner.snapshot()
        self.assertEqual(5, out["sevenDay"]["tokens"]["total"])
        self.assertNotIn(str(old), self.scanner._files)

    def test_a_small_read_budget_reports_partial(self):
        self.write("-a/s1.jsonl", line(-H, 1), line(-H + 1, 2))
        old, usage.READ_BUDGET = usage.READ_BUDGET, 10
        try:
            self.assertTrue(self.scanner.snapshot()["partial"])
        finally:
            usage.READ_BUDGET = old


class UsageEndpointTest(unittest.TestCase):
    def test_signed_endpoint_returns_the_snapshot(self):
        agent = Running()
        try:
            agent.store.add("Pixel-test", "ab" * 32)
            self.assertEqual(401, agent.request("GET", "/api/v1/usage")[0])
            code, body = agent.signed("GET", "/api/v1/usage", secret="ab" * 32)
            self.assertEqual(200, code)
            self.assertTrue(body["estimate"])
            for key in ("fiveHour", "sevenDay", "sessions", "folders", "measured"):
                self.assertIn(key, body)
        finally:
            agent.close()


if __name__ == "__main__":
    unittest.main()
