"""The agent's HTTP API: Tailscale owner check, CSRF header, pairing, signatures and the endpoints."""
import contextlib
import io
import secrets
import shutil
import socket
import struct
import subprocess
import threading
import time
import unittest
from unittest import mock

from helpers import HOME, OWNER, ROOT, Running, calls, server

import stats

SECRET = "ab" * 32


class AgentTest(unittest.TestCase):
    def setUp(self):
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)

    def tearDown(self):
        self.agent.close()

    # ---------------------------------------------------------------- dropped connections

    def test_a_client_that_hangs_up_before_the_answer_leaves_no_traceback(self):
        # The phone drops long polls: the answer then goes to a closed socket (EPIPE / ECONNRESET).
        wrote = threading.Event()

        def slow_answer(handler):
            time.sleep(0.5)  # the client is gone by now
            try:
                handler._send(200, b"x" * (4 * 1024 * 1024))
            finally:
                wrote.set()

        err = io.StringIO()
        with mock.patch.object(server.Handler, "do_GET", slow_answer), contextlib.redirect_stderr(err):
            s = socket.create_connection(("127.0.0.1", self.agent.port))
            s.sendall(f"GET /api/v1/info HTTP/1.1\r\nHost: x\r\nTailscale-User-Login: {OWNER}\r\n\r\n".encode())
            s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))  # close with a reset
            s.close()
            self.assertTrue(wrote.wait(10))
            time.sleep(0.3)
        self.assertNotIn("Traceback", err.getvalue())
        self.assertNotIn("BrokenPipeError", err.getvalue())
        # The agent keeps answering.
        code, _ = self.agent.signed("GET", "/api/v1/info", secret=SECRET)
        self.assertEqual(200, code)

    def test_a_reset_while_reading_the_request_is_quiet_too(self):
        err = io.StringIO()
        with mock.patch.object(server.Handler, "do_GET", side_effect=ConnectionResetError), \
                contextlib.redirect_stderr(err):
            s = socket.create_connection(("127.0.0.1", self.agent.port))
            s.sendall(f"GET /api/v1/info HTTP/1.1\r\nHost: x\r\nTailscale-User-Login: {OWNER}\r\n\r\n".encode())
            s.settimeout(5)
            self.assertEqual(b"", s.recv(100))  # closed without an answer
            s.close()
            time.sleep(0.3)
        self.assertNotIn("Traceback", err.getvalue())

    # ---------------------------------------------------------------- Tailscale owner

    def test_no_tailscale_login_is_forbidden_everywhere(self):
        for method, path in [("GET", "/api/v1/info"), ("GET", "/api/v1/folders"), ("POST", "/api/v1/pair"),
                             ("POST", "/api/v1/action"), ("GET", "/api/v1/update")]:
            code, _ = self.agent.request(method, path, {} if method == "POST" else None, login=None)
            self.assertEqual(403, code, path)

    def test_another_tailnet_user_is_forbidden_even_when_signed(self):
        code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET,
                                       headers={"Tailscale-User-Login": "someone@example.org"})
        self.assertEqual(403, code)
        self.assertEqual("forbidden", body["code"])

    def test_owner_login_is_case_insensitive(self):
        code, _ = self.agent.signed("GET", "/api/v1/info", secret=SECRET,
                                    headers={"Tailscale-User-Login": OWNER.upper()})
        self.assertEqual(200, code)

    # ---------------------------------------------------------------- CSRF header

    def test_post_without_requested_with_header_is_refused(self):
        for path in ("/api/v1/action", "/api/v1/pair", "/api/v1/create"):
            code, body = self.agent.request("POST", path, {}, headers={"X-Requested-With": None})
            self.assertEqual(400, code, path)
            self.assertEqual("missing header", body["error"])

    # ---------------------------------------------------------------- signatures

    def test_info_needs_a_signature(self):
        code, body = self.agent.request("GET", "/api/v1/info")
        self.assertEqual(401, code)
        self.assertEqual("unsigned", body["code"])

    def test_info_reports_versions_hostname_and_defaults(self):
        code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET)
        self.assertEqual(200, code)
        self.assertEqual(1, body["apiVersion"])
        self.assertRegex(body["agentVersion"], r"^(\d+\.\d+\.\d+|dev)$")
        self.assertTrue(body["hostname"])
        self.assertEqual({"model": "claude-sonnet-5-5", "effort": "high"}, body["defaults"])

    def test_app_version_header_is_logged_once_per_change_and_listed_in_info(self):
        with mock.patch("sys.stderr") as err:
            code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET)
            self.assertEqual({}, body["appVersions"])  # an older app sends none
            for _ in range(2):
                code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET,
                                               headers={"X-App-Version": "1.2.3-debug"})
            self.assertEqual(200, code)
            self.assertEqual({"Pixel-test": "1.2.3-debug"}, body["appVersions"])
            # Not signed, but never trusted either: junk is ignored, not logged.
            code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET,
                                           headers={"X-App-Version": "1.0 $(rm -rf ~)"})
            self.assertEqual({"Pixel-test": "1.2.3-debug"}, body["appVersions"])
        logged = "".join(c.args[0] for c in err.write.call_args_list)
        self.assertEqual(1, logged.count("device Pixel-test: app 1.2.3-debug"))
        self.assertNotIn("rm -rf", logged)

    def test_stats_need_a_signature_and_report_host_health(self):
        self.assertEqual(401, self.agent.request("GET", "/api/v1/stats")[0])
        code, body = self.agent.signed("GET", "/api/v1/stats", secret=SECRET)
        self.assertEqual(200, code)
        host = body["host"]
        for key in ("cpuPercent", "cores", "load", "memTotalBytes", "memAvailableBytes", "swapTotalBytes",
                    "swapFreeBytes", "diskTotalBytes", "diskFreeBytes", "uptimeSeconds", "bootTime"):
            self.assertIn(key, host)
        self.assertEqual("~/repos", host["diskPath"])
        self.assertIsInstance(body["sessions"], list)
        self.assertIsInstance(body["folders"], list)  # sizes arrive once the background walk has run

    def test_unknown_device_wrong_secret_skew_and_replay_are_refused(self):
        code, body = self.agent.signed("GET", "/api/v1/info", device="Stranger", secret=SECRET)
        self.assertEqual((401, "unknown_device"), (code, body["code"]))

        code, body = self.agent.signed("GET", "/api/v1/info", secret="cd" * 32)
        self.assertEqual((401, "bad_signature"), (code, body["code"]))

        code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET, ts=int(time.time()) - 120)
        self.assertEqual((401, "skew"), (code, body["code"]))

        nonce = secrets.token_hex(16)
        self.assertEqual(200, self.agent.signed("GET", "/api/v1/info", secret=SECRET, nonce=nonce)[0])
        code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET, nonce=nonce)
        self.assertEqual((401, "replay"), (code, body["code"]))

    def test_signature_covers_the_path_and_the_body(self):
        code, body = self.agent.signed("GET", "/api/v1/folders", secret=SECRET, sign_path="/api/v1/info")
        self.assertEqual((401, "bad_signature"), (code, body["code"]))
        # Body signed as one thing, sent as another.
        ts, nonce = str(int(time.time())), secrets.token_hex(16)
        import devices
        sig = devices.signature(SECRET, "POST", "/api/v1/action", ts, nonce, b'{"folder":"other","action":"log"}')
        code, body = self.agent.request("POST", "/api/v1/action", raw=b'{"folder":"myproject","action":"stop"}',
                                        headers={"X-CC-Device": "Pixel-test", "X-CC-Timestamp": ts,
                                                 "X-CC-Nonce": nonce, "X-CC-Signature": sig})
        self.assertEqual((401, "bad_signature"), (code, body["code"]))

    def test_revoked_device_is_refused(self):
        self.assertEqual(200, self.agent.signed("GET", "/api/v1/info", secret=SECRET)[0])
        self.agent.store.remove("Pixel-test")
        code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET)
        self.assertEqual((401, "unknown_device"), (code, body["code"]))

    def test_oversized_body_is_refused(self):
        code, body = self.agent.request("POST", "/api/v1/action", raw=b"x" * 5000)
        self.assertEqual(413, code)

    # ---------------------------------------------------------------- pairing

    def test_pairing_with_the_code_registers_the_device_once(self):
        code = self.agent.codes.issue()
        new_secret = secrets.token_hex(32)
        status, body = self.agent.request("POST", "/api/v1/pair",
                                          {"deviceName": "Pixel 9-a1b2", "secret": new_secret, "code": code})
        self.assertEqual(200, status, body)
        self.assertEqual("Pixel 9-a1b2", body["device"])
        self.assertEqual(1, body["apiVersion"])
        self.assertEqual(new_secret, self.agent.store.secret("Pixel 9-a1b2"))
        self.assertEqual(200, self.agent.signed("GET", "/api/v1/info", device="Pixel 9-a1b2", secret=new_secret)[0])
        # Single use.
        status, body = self.agent.request("POST", "/api/v1/pair",
                                          {"deviceName": "Another", "secret": new_secret, "code": code})
        self.assertEqual((403, "bad_code"), (status, body["code"]))

    def test_pairing_validates_name_and_secret_and_is_rate_limited(self):
        code = self.agent.codes.issue()
        status, body = self.agent.request("POST", "/api/v1/pair", {"deviceName": "../x", "secret": SECRET, "code": code})
        self.assertEqual((400, "bad_name"), (status, body["code"]))
        status, body = self.agent.request("POST", "/api/v1/pair", {"deviceName": "ok", "secret": "XYZ", "code": code})
        self.assertEqual((400, "bad_secret"), (status, body["code"]))
        for _ in range(3):
            self.agent.request("POST", "/api/v1/pair", {"deviceName": "ok", "secret": SECRET, "code": "000000x"})
        status, body = self.agent.request("POST", "/api/v1/pair", {"deviceName": "ok", "secret": SECRET, "code": code})
        self.assertEqual((429, "rate_limited"), (status, body["code"]))
        self.assertIsNone(self.agent.store.secret("ok"))

    # ---------------------------------------------------------------- folders and actions

    def test_folders_lists_repos_subfolders_but_not_hidden_ones(self):
        code, body = self.agent.signed("GET", "/api/v1/folders", secret=SECRET)
        self.assertEqual(200, code)
        names = [f["name"] for f in body["folders"]]
        self.assertIn("myproject", names)
        self.assertIn("other", names)
        self.assertNotIn(".hidden", names)
        f = next(f for f in body["folders"] if f["name"] == "myproject")
        self.assertEqual("down", f["health"])
        self.assertFalse(f["autostart"])

    def test_linked_worktree_siblings_are_not_listed_but_submodules_and_plain_folders_are(self):
        made = [ROOT / n for n in ("wtparent", "wtparent-feature", "wt-relative", "wt-bare", "sub-style", "plain")]
        self.addCleanup(lambda: [shutil.rmtree(d, ignore_errors=True) for d in made])
        git = ["git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "init.defaultBranch=main"]
        subprocess.run([*git, "init", "-q", str(made[0])], check=True)
        subprocess.run([*git, "-C", str(made[0]), "commit", "-q", "--allow-empty", "-m", "x"], check=True)
        subprocess.run([*git, "-C", str(made[0]), "worktree", "add", "-q", str(made[1])], check=True)
        for d in made[2:]:
            d.mkdir()
        (made[2] / ".git").write_text("gitdir: ../wtparent/.git/worktrees/wt-relative\n")  # relative gitdir
        (made[3] / ".git").write_text("gitdir: /srv/git/myproject.git/worktrees/wt-bare\n")  # bare repo's worktree
        (made[4] / ".git").write_text("gitdir: ../wtparent/.git/modules/sub-style\n")  # a submodule checkout

        code, body = self.agent.signed("GET", "/api/v1/folders", secret=SECRET)
        self.assertEqual(200, code)
        names = {f["name"] for f in body["folders"]}
        self.assertLessEqual({"wtparent", "sub-style", "plain", "myproject"}, names)
        self.assertFalse(names & {"wtparent-feature", "wt-relative", "wt-bare"}, names)
        code, body = self.agent.signed("POST", "/api/v1/action", {"folder": "wtparent-feature", "action": "start"},
                                       secret=SECRET)
        self.assertEqual((400, "unknown_folder"), (code, body["code"]))

        # The repository it belongs to still reports it (with its size) among its worktrees.
        trees = stats.folder_disk(made[0], home=HOME)["worktrees"]
        self.assertEqual(["~/repos/wtparent-feature"], [t["path"] for t in trees])

    def test_a_linked_worktree_marked_to_start_at_boot_stays_listed(self):
        wt = ROOT / "wt-autostart"
        wt.mkdir()
        self.addCleanup(shutil.rmtree, wt, ignore_errors=True)
        (wt / ".git").write_text("gitdir: ../myproject/.git/worktrees/wt-autostart\n")
        self.assertNotIn("wt-autostart", server.folders())
        server.AUTOSTART_FILE.parent.mkdir(parents=True, exist_ok=True)
        server.AUTOSTART_FILE.write_text(f"{wt.resolve()}\n")
        self.addCleanup(server.AUTOSTART_FILE.unlink, missing_ok=True)
        self.assertIn("wt-autostart", server.folders())  # boot starts it, so the app shows it and can turn it off

    def test_action_runs_claude_rc_on_a_listed_folder_only(self):
        code, body = self.agent.signed("POST", "/api/v1/action", {"folder": "myproject", "action": "start"}, secret=SECRET)
        self.assertEqual(200, code, body)
        self.assertEqual("claude-rc: did start", body["output"])
        self.assertEqual("myproject", body["status"]["name"])
        self.assertIn(f"start {ROOT / 'myproject'}", calls())

        for bad in ("../etc", "/etc", ".hidden", "nope", 5):
            code, body = self.agent.signed("POST", "/api/v1/action", {"folder": bad, "action": "start"}, secret=SECRET)
            self.assertEqual((400, "unknown_folder"), (code, body["code"]), bad)

    def test_action_and_key_allowlists(self):
        code, body = self.agent.signed("POST", "/api/v1/action", {"folder": "myproject", "action": "rm"}, secret=SECRET)
        self.assertEqual((400, "unknown_action"), (code, body["code"]))
        code, body = self.agent.signed("POST", "/api/v1/action",
                                       {"folder": "myproject", "action": "key", "key": "\x03"}, secret=SECRET)
        self.assertEqual((400, "key_not_allowed"), (code, body["code"]))
        code, body = self.agent.signed("POST", "/api/v1/action",
                                       {"folder": "myproject", "action": "autostart", "on": "yes"}, secret=SECRET)
        self.assertEqual((400, "bad_request"), (code, body["code"]))
        code, body = self.agent.signed("POST", "/api/v1/action",
                                       {"folder": "myproject", "action": "autostart", "on": True}, secret=SECRET)
        self.assertEqual(200, code)
        self.assertIn(f"autostart on {ROOT / 'myproject'}", calls())

    def test_permission_modes_are_never_passed_through(self):
        self.agent.signed("POST", "/api/v1/action", {"folder": "other", "action": "start",
                                                     "mode": "bypassPermissions"}, secret=SECRET)
        self.assertFalse(any("bypass" in c or "--permission-mode" in c for c in calls()))

    def test_create_validates_repo_and_folder_names(self):
        for repo in ("owner", "owner/repo/extra", "https://evil.example/owner/repo", "-x/repo", "owner/..",
                     "owner/.git", "git@github.com:owner/repo;rm -rf ~", 42):
            code, body = self.agent.signed("POST", "/api/v1/create", {"kind": "clone", "repo": repo}, secret=SECRET)
            self.assertEqual((400, "bad_repo"), (code, body["code"]), repo)
        for name in ("", ".", "..", ".hidden", "-x", "a/b", "x" * 101):
            code, body = self.agent.signed("POST", "/api/v1/create", {"kind": "new", "name": name}, secret=SECRET)
            self.assertEqual((400, "bad_name"), (code, body["code"]), name)
        code, body = self.agent.signed("POST", "/api/v1/create", {"kind": "new", "name": "other"}, secret=SECRET)
        self.assertEqual((409, "exists"), (code, body["code"]))

    def test_create_new_folder_runs_git_init(self):
        code, body = self.agent.signed("POST", "/api/v1/create", {"kind": "new", "name": "fresh-1"}, secret=SECRET)
        self.assertEqual(200, code, body)
        self.assertTrue((ROOT / "fresh-1" / ".git").is_dir())
        self.assertEqual("fresh-1", body["status"]["name"])

    def test_no_browser_page_or_unsigned_endpoints(self):
        # The page and its unsigned /api/... paths were removed: only the paired app gets anything.
        before = len(calls())
        for method, path in [("GET", "/"), ("GET", "/index.html"), ("GET", "/api/folders"),
                             ("POST", "/api/action"), ("POST", "/api/create")]:
            code, body = self.agent.request(method, path, {"folder": "myproject", "action": "start"}
                                            if method == "POST" else None)
            self.assertEqual(404, code, path)
            self.assertIsInstance(body, dict)
        self.assertEqual(before, len(calls()))

    def test_unknown_v1_path_is_404(self):
        code, body = self.agent.signed("GET", "/api/v1/nope", secret=SECRET)
        self.assertEqual((404, "not_found"), (code, body["code"]))


class LogLinkTest(unittest.TestCase):
    """Claude prints the session link as an OSC 8 hyperlink: the screen shows only the folder name,
    so the link has to come from the raw screen log."""

    SESSION = "https://claude.ai/code/session_01ExampleExampleExample?from=cli"

    def setUp(self):
        self.path = ROOT / "myproject"
        self.log = server.STATE_DIR / f"{server.session_name(self.path)}.log"
        self.log.parent.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        self.log.unlink(missing_ok=True)

    def test_session_hyperlink_is_read_from_the_log(self):
        self.log.write_bytes(
            b"\x1b[2mStart new sessions: https://claude.ai/code?environment=env_example\x1b[22m\r\n"
            + b"    \x1b]8;;" + self.SESSION.encode() + b"\x07myproject\x1b]8;;\x07\r\n"
            + b"\x1b[2mContinue coding https://claude.ai/code?environment=env_example\x1b[22m\r\n")
        self.assertEqual(self.SESSION, server.log_link(self.path))

    def test_generic_link_when_no_session_link_and_none_without_a_log(self):
        self.assertIsNone(server.log_link(self.path))
        self.log.write_bytes(b"see https://claude.ai/code?environment=env_example\x1b[22m\r\n")
        self.assertEqual("https://claude.ai/code?environment=env_example", server.log_link(self.path))

    def test_status_falls_back_to_the_log_only_when_running(self):
        self.log.write_bytes(b"\x1b]8;;" + self.SESSION.encode() + b"\x07myproject\x1b]8;;\x07")
        with mock.patch.object(server, "rc", return_value=(0, "ok")), \
                mock.patch.object(server, "screen_text", return_value="Remote Control active\nmyproject"):
            self.assertEqual(self.SESSION, server.status("myproject", self.path)["link"])
        with mock.patch.object(server, "rc", return_value=(3, "down")):
            self.assertIsNone(server.status("myproject", self.path)["link"])


class ParseGithubTest(unittest.TestCase):
    def test_accepted_forms(self):
        import server
        for text in ("owner/repo", "owner/repo.git", "https://github.com/owner/repo", "https://github.com/owner/repo/",
                     "git@github.com:owner/repo.git", "  owner/repo  "):
            self.assertEqual(("owner", "repo"), server.parse_github(text), text)


if __name__ == "__main__":
    unittest.main()
