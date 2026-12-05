"""The memory store (rc-web/memory.py) and its /api/v1/memory endpoints, in a temp folder."""
import json
import os
import secrets
import shutil
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from helpers import Running

import devices
import memory

SECRET = "cd" * 32


class StoreCase(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="memory-test-"))
        self.root = self.tmp / "memory"
        p = mock.patch.dict(os.environ, {"CLAUDE_CONTROL_MEMORY": str(self.root)})
        p.start()
        self.addCleanup(p.stop)
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def index(self):
        return (self.root / "MEMORY.md").read_text().splitlines()

    def consistent(self):
        """Every memory file has exactly one index line and every line names a file."""
        names = sorted(p.stem for p in self.root.glob("*.md") if p.name != "MEMORY.md")
        linked = [line.split("](")[1].split(")")[0][:-3] for line in self.index()]
        self.assertEqual(names, linked)


class StoreTest(StoreCase):
    def test_default_root_is_under_the_data_dir(self):
        with mock.patch.dict(os.environ, {"XDG_DATA_HOME": str(self.tmp / "data")}):
            del os.environ["CLAUDE_CONTROL_MEMORY"]
            self.assertEqual(self.tmp / "data" / "claude-control" / "memory", memory.root())

    def test_add_writes_claude_code_format_and_index(self):
        memory.add("tea-preference", "Prefers green tea", "user", "Likes it without sugar.\n")
        text = (self.root / "tea-preference.md").read_text()
        self.assertEqual("---\nname: tea-preference\ndescription: Prefers green tea\nmetadata:\n  type: user\n---\n\n"
                         "Likes it without sugar.\n", text)
        self.assertEqual(["- [tea-preference](tea-preference.md) — Prefers green tea"], self.index())

    def test_read_and_list(self):
        memory.add("b-one", "Second", "project", "body b")
        memory.add("a-one", "First", "feedback", "body a")
        listed = memory.list_memories()["memories"]
        self.assertEqual(["a-one", "b-one"], [m["name"] for m in listed])
        self.assertNotIn("body", listed[0])
        got = memory.read("a-one")["memory"]
        self.assertEqual(("First", "feedback", "body a"), (got["description"], got["type"], got["body"]))

    def test_list_of_nothing(self):
        self.assertEqual({"memories": []}, memory.list_memories())

    def test_edit_replaces_and_keeps_one_index_line(self):
        memory.add("fact", "Old", "user", "old")
        memory.add("other", "Other", "user", "x")
        memory.edit("fact", "New hook", "reference", "new body")
        self.assertEqual("new body", memory.read("fact")["memory"]["body"])
        self.assertEqual(["- [fact](fact.md) — New hook", "- [other](other.md) — Other"], self.index())
        self.consistent()

    def test_delete_removes_file_and_line(self):
        memory.add("fact", "F", "user", "x")
        memory.add("keep", "K", "user", "y")
        memory.delete("fact")
        self.assertFalse((self.root / "fact.md").exists())
        self.assertEqual(["- [keep](keep.md) — K"], self.index())
        memory.delete("keep")
        self.assertEqual([], self.index())

    def test_errors(self):
        memory.add("fact", "F", "user", "x")
        for call, status, code in [
            (lambda: memory.add("fact", "F", "user", "x"), 409, "exists"),
            (lambda: memory.edit("nope", "F", "user", "x"), 404, "unknown_memory"),
            (lambda: memory.delete("nope"), 404, "unknown_memory"),
            (lambda: memory.read("nope"), 404, "unknown_memory"),
            (lambda: memory.add("x", "F", "user", "b" * (memory.BODY_MAX + 1)), 413, "too_large"),
            (lambda: memory.add("x", "F", "secret", "b"), 400, "bad_request"),
            (lambda: memory.add("x", "  ", "user", "b"), 400, "bad_request"),
            (lambda: memory.add("x", "d" * 241, "user", "b"), 400, "bad_request"),
            (lambda: memory.add("x", "F", "user", None), 400, "bad_request"),
            (lambda: memory.add("x", "F", "user", "a\x00b"), 400, "bad_request"),
        ]:
            with self.assertRaises(memory.MemoryFailure) as cm:
                call()
            self.assertEqual((status, code), (cm.exception.status, cm.exception.code))
        self.consistent()

    def test_multibyte_body_is_capped_in_bytes(self):
        with self.assertRaises(memory.MemoryFailure):
            memory.add("x", "F", "user", "é" * (memory.BODY_MAX // 2 + 1))

    def test_bad_names_never_touch_the_disk(self):
        bad = ["../evil", "..", ".", "a/b", "a\\b", "/etc/passwd", "A", "Upper", "a_b", "a b", "-a", "a-", "a--b",
               "", "a.md", "MEMORY", "a" * 61, "a\x00b", "a\nb", ".hidden", "é", None, 5, ["a"]]
        for name in bad:
            for call in (lambda: memory.add(name, "F", "user", "x"), lambda: memory.edit(name, "F", "user", "x"),
                         lambda: memory.read(name), lambda: memory.delete(name)):
                with self.assertRaises(memory.MemoryFailure) as cm:
                    call()
                self.assertEqual(400, cm.exception.status, repr(name))
        self.assertEqual([], [p for p in self.tmp.rglob("*") if p != self.root])

    def test_delete_cannot_reach_a_neighbour_of_the_folder(self):
        victim = self.tmp / "victim.md"
        victim.write_text("keep me")
        memory.add("fact", "F", "user", "x")
        with self.assertRaises(memory.MemoryFailure):
            memory.delete("../victim")
        self.assertTrue(victim.exists())

    def test_a_symlinked_file_is_not_a_memory(self):
        memory.add("fact", "F", "user", "x")
        secret = self.tmp / "secret.txt"
        secret.write_text("private")
        (self.root / "leak.md").symlink_to(secret)
        self.assertEqual(["fact"], [m["name"] for m in memory.list_memories()["memories"]])
        with self.assertRaises(memory.MemoryFailure):
            memory.read("leak")
        with self.assertRaises(memory.MemoryFailure):
            memory.delete("leak")
        self.assertTrue(secret.exists())

    def test_description_with_newlines_cannot_add_lines_or_fields(self):
        memory.add("fact", "line one\n## Heading\ntype: user\n---", "user", "x")
        self.assertEqual(1, len(self.index()))
        self.assertEqual("line one ## Heading type: user ---", memory.read("fact")["memory"]["description"])
        header = (self.root / "fact.md").read_text().split("\n\n")[0]  # up to the blank line before the body
        self.assertEqual(["---", "name: fact"], header.splitlines()[:2])
        self.assertEqual(6, len(header.splitlines()))

    def test_a_body_that_looks_like_frontmatter_stays_the_body(self):
        body = "---\nname: other\ndescription: sneaky\n---\ntext"
        memory.add("fact", "Real", "user", body)
        got = memory.read("fact")["memory"]
        self.assertEqual(("Real", body), (got["description"], got["body"]))

    def test_index_is_rebuilt_from_files_so_it_cannot_drift(self):
        memory.add("one", "One", "user", "x")
        (self.root / "hand-made.md").write_text("---\nname: hand-made\ndescription: By hand\n---\nhi")
        (self.root / "MEMORY.md").write_text("- [ghost](ghost.md) — gone\n")
        memory.add("two", "Two", "user", "y")
        self.assertEqual(["- [hand-made](hand-made.md) — By hand", "- [one](one.md) — One",
                          "- [two](two.md) — Two"], self.index())
        self.consistent()

    def test_hand_written_file_without_frontmatter_is_listed(self):
        self.root.mkdir(parents=True)
        (self.root / "plain.md").write_text("just text")
        got = memory.read("plain")["memory"]
        self.assertEqual(("", "", "just text"), (got["description"], got["type"], got["body"]))

    def test_no_temp_files_are_left_behind_and_a_failed_write_keeps_the_old_file(self):
        memory.add("fact", "F", "user", "original")
        with mock.patch("memory.os.replace", side_effect=OSError("disk")):
            with self.assertRaises(OSError):
                memory.edit("fact", "F", "user", "changed")
        self.assertEqual("original", memory.read("fact")["memory"]["body"])
        self.assertEqual(["MEMORY.md", "fact.md"], sorted(p.name for p in self.root.iterdir()))

    def test_memory_count_is_capped(self):
        with mock.patch.object(memory, "MAX_MEMORIES", 2):
            memory.add("a", "A", "user", "x")
            memory.add("b", "B", "user", "x")
            with self.assertRaises(memory.MemoryFailure) as cm:
                memory.add("c", "C", "user", "x")
            self.assertEqual("too_many", cm.exception.code)


class ApiTest(StoreCase):
    def setUp(self):
        super().setUp()
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)
        self.addCleanup(self.agent.close)

    def call(self, method, path, body=None, signed=True, csrf=True, secret=SECRET):
        data = json.dumps(body).encode() if body is not None else b""
        ts, nonce = str(int(time.time())), secrets.token_hex(16)
        h = {"Content-Type": "application/json"}
        if signed:
            h.update({"X-CC-Device": "Pixel-test", "X-CC-Timestamp": ts, "X-CC-Nonce": nonce,
                      "X-CC-Signature": devices.signature(secret, method, path, ts, nonce, data)})
        h["X-Requested-With"] = "claude-rc-web" if csrf and method != "GET" else None
        return self.agent.request(method, path, raw=data if method != "GET" else None, headers=h)

    FACT = {"name": "tea", "description": "Likes tea", "type": "user", "body": "Green."}

    def test_full_cycle(self):
        self.assertEqual((200, {"memories": []}), self.call("GET", "/api/v1/memory"))
        code, r = self.call("POST", "/api/v1/memory", self.FACT)
        self.assertEqual(201, code)
        self.assertEqual("Green.", r["memory"]["body"])
        self.assertEqual((409, "exists"), self._err(self.call("POST", "/api/v1/memory", self.FACT)))
        code, r = self.call("PUT", "/api/v1/memory", {**self.FACT, "body": "Black."})
        self.assertEqual((200, "Black."), (code, r["memory"]["body"]))
        code, r = self.call("GET", "/api/v1/memory?name=tea")
        self.assertEqual((200, "Black."), (code, r["memory"]["body"]))
        code, r = self.call("GET", "/api/v1/memory")
        self.assertEqual(["tea"], [m["name"] for m in r["memories"]])
        self.assertEqual(["- [tea](tea.md) — Likes tea"], self.index())
        self.assertEqual((200, {"ok": True}), self.call("DELETE", "/api/v1/memory?name=tea"))
        self.assertEqual((404, "unknown_memory"), self._err(self.call("GET", "/api/v1/memory?name=tea")))
        self.assertEqual([], self.index())

    def _err(self, resp):
        return resp[0], resp[1]["code"]

    def test_missing_things(self):
        self.assertEqual((404, "unknown_memory"), self._err(self.call("PUT", "/api/v1/memory", self.FACT)))
        self.assertEqual((404, "unknown_memory"), self._err(self.call("DELETE", "/api/v1/memory?name=nope")))
        self.assertEqual((400, "bad_request"), self._err(self.call("DELETE", "/api/v1/memory")))

    def test_traversal_over_http(self):
        victim = self.tmp / "victim.md"
        victim.write_text("keep")
        for name in ("../victim", "%2e%2e%2fvictim", "..%2Fvictim", "/etc/passwd"):
            self.assertEqual(400, self.call("DELETE", f"/api/v1/memory?name={name}")[0], name)
            self.assertEqual(400, self.call("GET", f"/api/v1/memory?name={name}")[0], name)
        self.assertEqual(400, self.call("POST", "/api/v1/memory", {**self.FACT, "name": "../x"})[0])
        self.assertEqual(400, self.call("PUT", "/api/v1/memory", {**self.FACT, "name": "../victim"})[0])
        self.assertEqual("keep", victim.read_text())
        self.assertFalse((self.tmp / "x.md").exists())

    def test_must_be_signed_and_csrf_checked(self):
        self.call("POST", "/api/v1/memory", self.FACT)
        for method, path, body in [("GET", "/api/v1/memory", None), ("POST", "/api/v1/memory", self.FACT),
                                   ("PUT", "/api/v1/memory", self.FACT), ("DELETE", "/api/v1/memory?name=tea", None)]:
            self.assertEqual(401, self.call(method, path, body, signed=False)[0], method)
            self.assertEqual(401, self.call(method, path, body, secret="ee" * 32)[0], method)
            if method != "GET":
                self.assertEqual(400, self.call(method, path, body, csrf=False)[0], method)
        self.assertEqual(["tea"], [m["name"] for m in memory.list_memories()["memories"]])

    def test_other_tailnet_users_are_refused(self):
        code, _ = self.agent.request("DELETE", "/api/v1/memory?name=tea", login="stranger@example.com")
        self.assertEqual(403, code)

    def test_signature_covers_the_name(self):
        self.call("POST", "/api/v1/memory", self.FACT)
        ts, nonce = str(int(time.time())), secrets.token_hex(16)
        sig = devices.signature(SECRET, "DELETE", "/api/v1/memory?name=other", ts, nonce, b"")
        code, _ = self.agent.request("DELETE", "/api/v1/memory?name=tea", headers={
            "X-Requested-With": "claude-rc-web", "X-CC-Device": "Pixel-test", "X-CC-Timestamp": ts,
            "X-CC-Nonce": nonce, "X-CC-Signature": sig})
        self.assertEqual(401, code)
        self.assertTrue((self.root / "tea.md").exists())

    def test_body_caps_and_bad_json(self):
        big = {**self.FACT, "body": "x" * (memory.BODY_MAX + 1)}
        self.assertEqual((413, "too_large"), self._err(self.call("POST", "/api/v1/memory", big)))
        huge = {**self.FACT, "body": "x" * (5 * memory.BODY_MAX)}
        self.assertEqual((413, "too_large"), self._err(self.call("POST", "/api/v1/memory", huge)))
        self.assertEqual(400, self.agent.request("PUT", "/api/v1/memory", raw=b"[1]", headers=self._hdr("PUT", b"[1]"))[0])
        self.assertEqual(400, self.call("POST", "/api/v1/memory", {**self.FACT, "type": "x"})[0])

    def _hdr(self, method, data):
        ts, nonce = str(int(time.time())), secrets.token_hex(16)
        return {"X-Requested-With": "claude-rc-web", "X-CC-Device": "Pixel-test", "X-CC-Timestamp": ts,
                "X-CC-Nonce": nonce, "X-CC-Signature": devices.signature(SECRET, method, "/api/v1/memory", ts, nonce, data)}

    def test_info_lists_the_feature(self):
        code, info = self.call("GET", "/api/v1/info")
        self.assertIn("memory", info["features"])

    def test_other_paths_with_put_and_delete_are_404(self):
        self.assertEqual(404, self.call("DELETE", "/api/v1/folders")[0])


if __name__ == "__main__":
    unittest.main()
