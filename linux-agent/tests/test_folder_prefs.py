"""Folder preferences (API.md "Folder preferences"): which folders the apps show and pin, kept on the PC."""
import json
import os
import shutil
import stat
import threading
import unittest

from helpers import HOME, OWNER, ROOT, Running, server

SECRET = "ab" * 32
FILE = HOME / ".config" / "claude-control" / "folder-prefs.json"


class FolderPrefsTest(unittest.TestCase):
    def setUp(self):
        FILE.unlink(missing_ok=True)
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)
        for n in ("pa", "pb", "pc"):
            (ROOT / n).mkdir(exist_ok=True)

    def tearDown(self):
        self.agent.close()
        for n in ("pa", "pb", "pc", "pnew", "pclone"):
            shutil.rmtree(ROOT / n, ignore_errors=True)
        FILE.unlink(missing_ok=True)

    def get(self):
        return self.agent.signed("GET", "/api/v1/folder_prefs", secret=SECRET)

    def post(self, body):
        return self.agent.signed("POST", "/api/v1/folder_prefs", body, secret=SECRET)

    def test_feature_is_advertised_and_a_new_pc_is_unconfigured(self):
        self.assertIn("folder_prefs", self.agent.signed("GET", "/api/v1/info", secret=SECRET)[1]["features"])
        code, body = self.get()
        self.assertEqual(200, code)
        self.assertEqual({"configured": False, "shown": [], "pinned": [], "revision": 0}, body)

    def test_needs_a_signature_and_the_csrf_header(self):
        self.assertEqual(401, self.agent.request("GET", "/api/v1/folder_prefs")[0])
        code, _ = self.agent.request("POST", "/api/v1/folder_prefs", {"show": ["pa"]}, headers={"X-Requested-With": None})
        self.assertEqual(400, code)

    def test_first_time_init_shows_the_listed_folders_once(self):
        code, body = self.post({"init": {"shown": ["pa", "pb"]}})
        self.assertEqual(200, code, body)
        self.assertEqual((True, ["pa", "pb"]), (body["configured"], body["shown"]))
        # A second device doing the first-time choice later changes nothing.
        code, body = self.post({"init": {"shown": ["pc"]}})
        self.assertEqual(["pa", "pb"], body["shown"])

    def test_show_hide_pin_unpin(self):
        self.post({"init": {"shown": ["pa"]}})
        _, body = self.post({"show": ["pb"], "pin": ["pb", "pc"]})
        self.assertEqual((["pa", "pb", "pc"], ["pb", "pc"]), (body["shown"], body["pinned"]))  # pin also shows
        _, body = self.post({"hide": ["pb"], "unpin": ["pc"]})
        self.assertEqual((["pa", "pc"], []), (body["shown"], body["pinned"]))  # hide also unpins
        self.assertTrue((ROOT / "pb").is_dir())  # hiding only changes the view

    def test_unknown_or_malformed_names_refuse_the_whole_request(self):
        self.post({"init": {"shown": ["pa"]}})
        for bad in ({"show": ["pb", "../etc"]}, {"show": ["nope"]}, {"hide": "pa"}, {"pin": [1]}, {"init": []},
                    {"show": ["pb"], "hide": ["missing"]}):
            code, body = self.post(bad)
            self.assertEqual(400, code, bad)
        self.assertEqual(["pa"], self.get()[1]["shown"])  # nothing of the refused requests was applied

    def test_folders_that_vanished_are_not_reported(self):
        self.post({"init": {"shown": ["pa", "pb"]}, "pin": ["pb"]})
        shutil.rmtree(ROOT / "pb")
        _, body = self.get()
        self.assertEqual((["pa"], []), (body["shown"], body["pinned"]))

    def test_file_is_private_and_valid_json(self):
        self.post({"init": {"shown": ["pa"]}})
        self.assertEqual(0o600, stat.S_IMODE(os.stat(FILE).st_mode))
        self.assertEqual(0o700, stat.S_IMODE(os.stat(FILE.parent).st_mode))
        self.assertEqual(["pa"], json.loads(FILE.read_text())["shown"])
        self.assertEqual([], [p for p in FILE.parent.iterdir() if p.name.startswith(".folder-prefs.json.") and p.suffix != ".lock"])

    def test_garbage_in_the_file_reads_as_unconfigured(self):
        FILE.parent.mkdir(parents=True, exist_ok=True)
        FILE.write_text("{not json")
        self.assertFalse(self.get()[1]["configured"])
        FILE.write_text(json.dumps({"configured": True, "shown": "x", "pinned": [3], "revision": "z"}))
        self.assertEqual({"configured": True, "shown": [], "pinned": [], "revision": 0}, self.get()[1])

    def test_two_devices_changing_at_once_both_land(self):
        self.post({"init": {"shown": []}})
        names = [f"pp{i}" for i in range(12)]
        for n in names:
            (ROOT / n).mkdir(exist_ok=True)
        try:
            results = []

            def show(n):
                results.append(self.post({"show": [n]})[0])

            threads = [threading.Thread(target=show, args=(n,)) for n in names]
            for t in threads:
                t.start()
            for t in threads:
                t.join()
            self.assertEqual([200] * 12, results)
            self.assertEqual(sorted(names), sorted(self.get()[1]["shown"]))
        finally:
            for n in names:
                shutil.rmtree(ROOT / n, ignore_errors=True)

    def test_a_folder_created_from_the_app_starts_shown_and_others_start_hidden(self):
        self.post({"init": {"shown": ["pa"]}})
        code, body = self.agent.signed("POST", "/api/v1/create", {"kind": "new", "name": "pnew"}, secret=SECRET)
        self.assertEqual(200, code, body)
        _, prefs = self.get()
        self.assertEqual(["pa", "pnew"], prefs["shown"])
        self.assertNotIn("pb", prefs["shown"])  # a folder that just appeared on disk is hidden

    def test_a_folder_created_before_the_first_time_choice_is_kept_by_it(self):
        self.agent.signed("POST", "/api/v1/create", {"kind": "new", "name": "pnew"}, secret=SECRET)
        before = self.get()[1]
        self.assertEqual((False, ["pnew"]), (before["configured"], before["shown"]))
        _, after = self.post({"init": {"shown": ["pa"]}})
        self.assertEqual((True, ["pnew", "pa"]), (after["configured"], after["shown"]))

    def test_folders_report_when_they_were_last_used(self):
        import chat
        d = chat.project_dir(ROOT / "pa")
        d.mkdir(parents=True, exist_ok=True)
        (d / "11111111-1111-1111-1111-111111111111.jsonl").write_text("{}\n")
        os.utime(d / "11111111-1111-1111-1111-111111111111.jsonl", (1_700_000_000, 1_700_000_000))
        _, body = self.agent.signed("GET", "/api/v1/folders", secret=SECRET)
        by = {f["name"]: f for f in body["folders"]}
        self.assertEqual(1_700_000_000, by["pa"]["lastUsed"])
        self.assertIsNone(by["pb"]["lastUsed"])
        shutil.rmtree(d, ignore_errors=True)

    def test_first_time_choice_with_hundreds_of_long_names_fits_in_one_request(self):
        names = [f"p-{i:03d}-" + "x" * 90 for i in range(400)]
        try:
            for n in names:
                (ROOT / n).mkdir(exist_ok=True)
            body = {"init": {"shown": names}}
            self.assertGreater(len(json.dumps(body)), 40_000)  # many times the 4096 every other endpoint allows
            code, got = self.post(body)
            self.assertEqual(200, code, got)
            self.assertEqual(sorted(names), sorted(got["shown"]))
        finally:
            for n in names:
                shutil.rmtree(ROOT / n, ignore_errors=True)

    def test_other_endpoints_keep_the_small_limit_and_prefs_has_its_own_cap(self):
        self.assertEqual(413, self.agent.signed("POST", "/api/v1/action", {"folder": "pa", "action": "x" * 5000}, secret=SECRET)[0])
        self.assertEqual(413, self.oversized_post("/api/v1/folder_prefs", 2 * 1024 * 1024))

    def oversized_post(self, path, length):
        """Only the headers of a too-big body: the agent refuses on Content-Length without reading it, so a client
        still writing a real 2 MiB body could get a broken pipe instead of the 413."""
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.agent.port, timeout=30)
        try:
            conn.putrequest("POST", path)
            for k, v in {"Tailscale-User-Login": OWNER, "X-Requested-With": "claude-rc-web",
                         "Content-Type": "application/json", "Content-Length": str(length)}.items():
                conn.putheader(k, v)
            conn.endheaders()
            return conn.getresponse().status
        finally:
            conn.close()

    def test_a_failing_lock_setup_does_not_hang_later_requests(self):
        import unittest.mock
        with unittest.mock.patch.object(server.folder_prefs, "_file", side_effect=OSError("denied")):
            code, _ = self.post({"show": ["pa"]})
            self.assertGreaterEqual(code, 500)
        done = []
        t = threading.Thread(target=lambda: done.append(self.post({"show": ["pa"]})[0]), daemon=True)
        t.start()
        t.join(10)
        self.assertEqual([200], done, "the thread lock was left held")

    def test_a_failing_preferences_file_does_not_fail_a_create(self):
        import unittest.mock
        with unittest.mock.patch.object(server.folder_prefs, "note_created", side_effect=OSError("disk full")):
            code, body = self.agent.signed("POST", "/api/v1/create", {"kind": "new", "name": "pnew"}, secret=SECRET)
        self.assertEqual(200, code, body)
        self.assertTrue((ROOT / "pnew").is_dir())


if __name__ == "__main__":
    unittest.main()
