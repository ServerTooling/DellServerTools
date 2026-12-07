"""Search over transcripts and memory notes: literal matching, bounds, symlinks, and the endpoint."""
import json
import os
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from helpers import HOME, Running

import chat
import memory
import search

SECRET = "ab" * 32
SID = "11111111-2222-3333-4444-555555555555"


def line(role, text):
    return json.dumps({"type": role, "message": {"role": role, "content": text}}) + "\n"


class SearchCase(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="search-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.proj = self.tmp / "proj"
        self.proj.mkdir()
        p = mock.patch.dict(os.environ, {"CLAUDE_CONTROL_MEMORY": str(self.tmp / "memory")})
        p.start()
        self.addCleanup(p.stop)

    def conv(self, name, *lines):
        f = self.proj / f"{name}.jsonl"
        f.write_text("".join(lines))
        return f

    def run_(self, q, clock=None):
        kw = {"clock": clock} if clock else {}
        return search.run(q, {"myproject": self.proj}, lambda p: "T-" + p.stem, **kw)


class ChatSearchTest(SearchCase):
    def test_finds_text_case_insensitively_with_a_short_snippet(self):
        self.conv("a", line("user", "x" * 300 + " Needle in a haystack " + "y" * 300))
        r = self.run_("needle IN")
        self.assertEqual(1, len(r["chats"]))
        c = r["chats"][0]
        self.assertEqual(("myproject", "a", "T-a"), (c["folder"], c["session"], c["title"]))
        self.assertLessEqual(len(c["snippets"][0]), search.SNIPPET + 2)
        self.assertIn("Needle in", c["snippets"][0])
        self.assertFalse(r["partial"])

    def test_query_is_literal_not_a_pattern(self):
        self.conv("a", line("user", "price is a+b (ok)"), line("user", "aaab"))
        self.assertEqual(1, len(self.run_("a+b")["chats"]))
        self.assertEqual(0, len(self.run_(".*")["chats"]))
        self.assertEqual(1, len(self.run_("(ok)")["chats"]))

    def test_text_blocks_count_but_tool_results_do_not(self):
        blocks = {"type": "assistant", "message": {"content": [
            {"type": "tool_use", "input": {"command": "secretword"}},
            {"type": "text", "text": "visible words"}]}}
        self.conv("a", json.dumps(blocks) + "\n")
        self.assertEqual(1, len(self.run_("visible")["chats"]))
        self.assertEqual(0, len(self.run_("secretword")["chats"]))

    def test_non_ascii_and_escaped_text(self):
        self.conv("a", line("user", 'say "héllo" there'))
        self.assertEqual(1, len(self.run_("héllo")["chats"]))
        self.assertEqual(1, len(self.run_('"h')["chats"]))

    def test_a_phrase_matches_across_line_breaks_tabs_and_runs_of_spaces(self):
        self.conv("a", line("user", "run the deploy\nscript now"))
        self.conv("b", line("user", "the deploy \t  script"))
        self.conv("c", line("user", "script before deploy"))
        self.assertEqual({"a", "b"}, {c["session"] for c in self.run_("deploy script")["chats"]})

    def test_bad_lines_are_skipped(self):
        self.conv("a", "not json\n", "[1]\n", line("user", "found me"))
        self.assertEqual(1, len(self.run_("found")["chats"]))

    def test_newest_first_and_result_cap_says_partial(self):
        for i in range(search.MAX_CHATS + 5):
            f = self.conv(f"s{i:03}", line("user", "common word"))
            os.utime(f, (1000 + i, 1000 + i))
        r = self.run_("common")
        self.assertEqual(search.MAX_CHATS, len(r["chats"]))
        self.assertEqual("s{:03}".format(search.MAX_CHATS + 4), r["chats"][0]["session"])
        self.assertTrue(r["partial"])
        self.assertEqual("results", r["reason"])

    def test_file_bound(self):
        for i in range(5):
            self.conv(f"s{i}", line("user", "nothing"))
        with mock.patch.object(search, "MAX_FILES", 2):
            r = self.run_("zzzz")
        self.assertEqual(("files", 2), (r["reason"], r["scannedFiles"]))
        self.assertTrue(r["partial"])

    def test_byte_bound(self):
        self.conv("a", *[line("user", "filler text") for _ in range(50)])
        with mock.patch.object(search, "MAX_BYTES", 100):
            r = self.run_("zzzz")
        self.assertEqual("bytes", r["reason"])

    def test_time_bound(self):
        for i in range(3):
            self.conv(f"s{i}", line("user", "nothing"))
        ticks = iter(range(0, 1000, 10))
        r = self.run_("zzzz", clock=lambda: next(ticks))
        self.assertEqual("time", r["reason"])
        self.assertTrue(r["partial"])

    def test_symlinked_transcripts_and_folders_are_not_followed(self):
        outside = self.tmp / "outside"
        outside.mkdir()
        (outside / "x.jsonl").write_text(line("user", "outside secret"))
        (self.proj / "link.jsonl").symlink_to(outside / "x.jsonl")
        link_dir = self.tmp / "linkdir"
        link_dir.symlink_to(outside)
        r = search.run("outside", {"myproject": self.proj, "bad": link_dir}, lambda p: "")
        self.assertEqual([], r["chats"])

    def test_query_limits(self):
        for q in ("", "a", " " * 5, "x" * 101, None):
            with self.assertRaises(search.SearchError):
                search.run(q, {}, lambda p: "")


class NoteSearchTest(SearchCase):
    def test_notes_match_name_description_and_body(self):
        memory.add("tea-preference", "Prefers green tea", "user", "No sugar please.")
        memory.add("other-note", "Unrelated", "project", "The Quokka lives here.")
        self.assertEqual(["tea-preference"], [n["name"] for n in self.run_("GREEN")["notes"]])
        n = self.run_("quokka")["notes"][0]
        self.assertEqual("other-note", n["name"])
        self.assertIn("Quokka", n["snippet"])
        self.assertEqual("other-note", self.run_("note")["notes"][0]["name"])

    def test_symlinked_notes_are_ignored(self):
        memory.add("real-note", "Real", "user", "body")
        out = self.tmp / "evil.md"
        out.write_text("---\ndescription: leak\n---\nleakword")
        (self.tmp / "memory" / "evil-note.md").symlink_to(out)
        self.assertEqual([], self.run_("leakword")["notes"])


class EndpointTest(unittest.TestCase):
    def setUp(self):
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)
        self.addCleanup(self.agent.close)

    def get(self, path):
        return self.agent.signed("GET", path, secret=SECRET)

    def test_feature_flag_and_signed_search(self):
        self.assertIn("search", self.get("/api/v1/info")[1]["features"])
        self.assertEqual(401, self.agent.request("GET", "/api/v1/search?q=abc")[0])
        proj = chat.project_dir(HOME / "repos" / "myproject")
        proj.mkdir(parents=True, exist_ok=True)
        (proj / f"{SID}.jsonl").write_text(line("user", "remember the quokka plan"))
        code, body = self.get("/api/v1/search?q=quokka")
        self.assertEqual(200, code)
        self.assertEqual([("myproject", SID)], [(c["folder"], c["session"]) for c in body["chats"]])
        self.assertEqual(400, self.get("/api/v1/search?q=a")[0])
        self.assertEqual(400, self.get("/api/v1/search")[0])

    def test_queries_are_not_logged(self):
        import server
        self.assertEqual("GET /api/v1/search?… HTTP/1.1 200",
                         server.redact_query("GET /api/v1/search?q=hunter2 HTTP/1.1 200"))
        self.assertEqual("GET /api/v1/memory?name=x HTTP/1.1", server.redact_query("GET /api/v1/memory?name=x HTTP/1.1"))


if __name__ == "__main__":
    unittest.main()
