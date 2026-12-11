"""Logs to Grafana Loki (API.md "Logs"): settings from the app, scrubbing, and pushes to a fake Loki."""
import base64
import json
import stat
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from helpers import HOME, Running, server

import logship

SECRET = "cd" * 32
CONFIG = HOME / ".config" / "claude-control" / "loki.json"
CURSOR = HOME / ".cache" / "claude-rc" / "loki-cursor"
TOKEN = "glc_" + "x" * 40


class FakeLoki:
    """Records pushes; answers with `status`."""

    def __init__(self):
        self.pushes, self.status = [], 204
        fake = self

        class H(BaseHTTPRequestHandler):
            def do_POST(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                fake.pushes.append((self.path, self.headers.get("Authorization"), json.loads(body)))
                self.send_response(fake.status)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *a):
                pass

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.url = f"http://127.0.0.1:{self.srv.server_address[1]}"
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()


def entry(cursor, msg, unit="claude-rc-web.service", ts=1765400000000000):
    return json.dumps({"__CURSOR": cursor, "MESSAGE": msg, "_SYSTEMD_USER_UNIT": unit, "__REALTIME_TIMESTAMP": str(ts)})


class Journal:
    """Stands in for journalctl: hands out the lines after the cursor it is given."""

    def __init__(self, lines):
        self.lines, self.cursors = lines, []

    def __call__(self, cursor):
        self.cursors.append(cursor)
        cs = [json.loads(line)["__CURSOR"] for line in self.lines]
        start = cs.index(cursor) + 1 if cursor in cs else 0
        return "\n".join(self.lines[start:])


class LogsTest(unittest.TestCase):
    def setUp(self):
        CONFIG.unlink(missing_ok=True)
        CURSOR.unlink(missing_ok=True)
        self.loki = FakeLoki()
        self.journal = Journal([entry("c1", "claude-rc agent 1.9.0 on http://127.0.0.1:8787 for owner@example.com"),
                                entry("c2", "boot: started myproject", unit="claude-rc-autostart.service")])
        server.LOGS = logship.Shipper(journal=self.journal, host="mypc")
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)

    def tearDown(self):
        self.agent.close()
        self.loki.close()
        CONFIG.unlink(missing_ok=True)
        CURSOR.unlink(missing_ok=True)

    def post(self, body):
        return self.agent.signed("POST", "/api/v1/logs", body, secret=SECRET)

    def test_feature_is_advertised_and_logs_start_off(self):
        self.assertIn("logs", self.agent.signed("GET", "/api/v1/info", secret=SECRET)[1]["features"])
        code, body = self.agent.signed("GET", "/api/v1/logs", secret=SECRET)
        self.assertEqual(200, code)
        self.assertFalse(body["configured"])
        self.assertFalse(body["tokenSet"])
        self.assertEqual([], self.journal.cursors)  # nothing is read while off

    def test_saving_ships_right_away_with_labels_basic_auth_and_scrubbed_lines(self):
        code, body = self.post({"url": self.loki.url + "/", "user": "123456", "token": TOKEN})
        self.assertEqual(200, code, body)
        self.assertTrue(body["configured"])
        self.assertTrue(body["tokenSet"])
        self.assertEqual(2, body["shipped"])
        self.assertIsNone(body["lastError"])
        self.assertNotIn(TOKEN, json.dumps(body))  # the token is never sent back
        path, auth, payload = self.loki.pushes[0]
        self.assertEqual("/loki/api/v1/push", path)
        self.assertEqual("Basic " + base64.b64encode(f"123456:{TOKEN}".encode()).decode(), auth)
        streams = {s["stream"]["unit"]: s for s in payload["streams"]}
        self.assertEqual({"service": "claude-rc", "host": "mypc", "unit": "claude-rc-web"},
                         streams["claude-rc-web"]["stream"])
        line = streams["claude-rc-web"]["values"][0]
        self.assertEqual("1765400000000000000", line[0])  # nanoseconds
        self.assertNotIn("owner@example.com", line[1])
        self.assertIn("<login>", line[1])
        self.assertEqual("boot: started myproject", streams["claude-rc-autostart"]["values"][0][1])
        self.assertEqual("c2", CURSOR.read_text())

    def test_the_token_file_is_private_and_a_blank_token_keeps_it(self):
        self.post({"url": self.loki.url, "user": "1", "token": TOKEN})
        self.assertEqual(0o600, stat.S_IMODE(CONFIG.stat().st_mode))
        code, body = self.post({"url": self.loki.url, "user": "2", "token": ""})
        self.assertEqual(200, code)
        self.assertEqual("2", body["user"])
        self.assertEqual(TOKEN, json.loads(CONFIG.read_text())["token"])

    def test_bad_settings_are_refused(self):
        for req, code in [({"url": "ftp://x", "token": TOKEN}, "bad_url"),
                          ({"url": "http://logs.example.org", "token": TOKEN}, "bad_url"),  # token in the clear
                          ({"url": "https://u:p@logs.example.org", "token": TOKEN}, "bad_url"),
                          ({"url": "https://logs.example.org", "user": "a b", "token": TOKEN}, "bad_user"),
                          ({"url": "https://logs.example.org", "token": "has space"}, "bad_token"),
                          ({"url": "https://logs.example.org"}, "bad_token")]:
            status, body = self.post(req)
            self.assertEqual((400, code), (status, body.get("code")), req)
        self.assertFalse(CONFIG.exists())

    def test_clear_turns_shipping_off(self):
        self.post({"url": self.loki.url, "token": TOKEN})
        code, body = self.post({"clear": True})
        self.assertEqual(200, code)
        self.assertFalse(body["configured"])
        self.assertFalse(CONFIG.exists())

    def test_bearer_token_without_a_user(self):
        self.post({"url": self.loki.url, "token": TOKEN})
        self.assertEqual("Bearer " + TOKEN, self.loki.pushes[0][1])

    def test_an_outage_keeps_the_lines_for_the_next_round(self):
        self.loki.status = 503
        code, body = self.post({"url": self.loki.url, "token": TOKEN})
        self.assertEqual(200, code)
        self.assertIn("503", body["lastError"])
        self.assertFalse(CURSOR.exists())
        self.loki.status = 204
        self.assertEqual(2, server.LOGS.ship_once())
        self.assertIsNone(server.LOGS.view()["lastError"])
        self.assertEqual(2, len(self.loki.pushes))
        self.assertEqual(self.loki.pushes[0][2], self.loki.pushes[1][2])  # the same lines again

    def test_a_refused_push_is_not_retried_forever_and_says_why(self):
        self.loki.status = 401
        _, body = self.post({"url": self.loki.url, "token": TOKEN})
        self.assertEqual("Loki refused the user or token (401)", body["lastError"])
        self.assertEqual("c2", CURSOR.read_text())
        self.journal.lines.append(entry("c3", "later"))
        self.loki.status = 204
        self.assertEqual(1, server.LOGS.ship_once())
        self.assertEqual("c2", self.journal.cursors[-1])

    def test_later_rounds_continue_from_the_saved_position(self):
        self.post({"url": self.loki.url, "token": TOKEN})
        self.assertEqual(0, server.LOGS.ship_once())
        self.assertEqual([None, "c2"], self.journal.cursors)
        self.assertEqual(1, len(self.loki.pushes))


class ScrubTest(unittest.TestCase):
    def test_scrub(self):
        cases = {
            "owner@example.com GET /api/v1/info HTTP/1.1": "<login> GET /api/v1/info HTTP/1.1",
            "token=abc123 and password: hunter2": "token=<redacted> and password: <redacted>",
            "secret " + "ab" * 32: "secret <hex>",
            "exit code 1": "exit code 1",
        }
        for raw, want in cases.items():
            self.assertEqual(want, logship.scrub(raw), raw)
        self.assertNotIn("abcdefghijkl", logship.scrub("curl -H 'Authorization: Basic abcdefghijkl'"))
        self.assertNotIn("abcdefghijkl", logship.scrub("sent Bearer abcdefghijkl"))


if __name__ == "__main__":
    unittest.main()
