"""Sends the agent's own log (its user units' journal) to Grafana Loki's push API (API.md "Logs").

The app sets the Loki URL, user and token once (POST /api/v1/logs); they are kept in the agent's config folder,
readable by this user only, and the token is never returned or logged. Lines are scrubbed before they leave the PC:
logins and email addresses, and anything that looks like a credential, become placeholders. Read positions advance
only once Loki has the lines, or refused them for good, so a network outage delays lines instead of losing them.
"""
import base64
import json
import os
import re
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import devices

UNITS = ("claude-rc-web.service", "claude-rc-autostart.service")
BATCH = 1000                  # journal lines per round
FIRST_WINDOW = "-30min"       # with no saved position, only recent lines: earlier ones were the previous run's
INTERVAL = float(os.environ.get("RC_LOKI_INTERVAL", "60"))
MAX_URL = 300
USER_RE = re.compile(r"[A-Za-z0-9._@-]{0,64}")
TOKEN_RE = re.compile(r"[\x21-\x7e]{1,2048}")

_EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
_SECRET_KV = re.compile(r"(?i)\b(token|secret|password|passwd|signature|sig|api[_-]?key|authorization)([=:]\s*)\S+")
_BEARER = re.compile(r"(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}")
_LONG_HEX = re.compile(r"\b[0-9a-f]{40,}\b")


class LogsError(Exception):
    def __init__(self, code, message, status=400):
        super().__init__(message)
        self.code, self.status = code, status


def scrub(line):
    """A log line safe to send: no logins, email addresses, tokens, signatures or secrets."""
    line = _EMAIL.sub("<login>", line)
    line = _BEARER.sub(lambda m: m.group(1) + " <redacted>", line)
    line = _SECRET_KV.sub(lambda m: m.group(1) + m.group(2) + "<redacted>", line)
    return _LONG_HEX.sub("<hex>", line)


def _config_file():
    return devices.config_dir() / "loki.json"


def _state_file():
    return Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "claude-rc" / "loki-cursor"


def _valid_url(url):
    try:
        u = urllib.parse.urlsplit(url)
    except ValueError:
        return False
    if u.username or u.password or u.query or u.fragment or not u.hostname:
        return False
    # Plain http only to this machine (a local Loki, and the tests): a token must not cross a network unencrypted.
    return u.scheme == "https" or (u.scheme == "http" and u.hostname in ("127.0.0.1", "localhost", "::1"))


class Shipper:
    def __init__(self, journal=None, now=time.time, host=None):
        self.journal = journal or self._journalctl
        self.now = now
        self.host = host or socket.gethostname().split(".")[0]
        self.lock = threading.Lock()      # one round at a time
        self.wake = threading.Event()
        self.last_push = None             # epoch seconds of the last accepted push
        self.last_error = None            # a fixed sentence, never Loki's reply body
        self.shipped = 0

    # Settings ---------------------------------------------------------------------------------------------------

    def _read(self):
        try:
            d = json.loads(_config_file().read_text())
        except (OSError, ValueError):
            return {}
        return d if isinstance(d, dict) else {}

    def view(self):
        d = self._read()
        on = bool(d.get("url") and d.get("token"))
        return {"configured": on, "url": d.get("url", ""), "user": d.get("user", ""), "tokenSet": bool(d.get("token")),
                "lastPush": int(self.last_push) if self.last_push else None,
                "lastError": self.last_error if on else None, "shipped": self.shipped}

    def configure(self, req):
        """Applies {url, user, token} (a blank or missing token keeps the saved one) or {clear: true}."""
        if req.get("clear") is True:
            _config_file().unlink(missing_ok=True)
            self.last_error = None
            return self.view()
        url, user, token = req.get("url", ""), req.get("user", ""), req.get("token")
        if not isinstance(url, str) or len(url) > MAX_URL or not _valid_url(url.strip()):
            raise LogsError("bad_url", "url: the Loki base URL, https://")
        if not isinstance(user, str) or not USER_RE.fullmatch(user.strip()):
            raise LogsError("bad_user", "user: Grafana Cloud's numeric Loki user, or empty")
        if token is not None and (not isinstance(token, str) or (token.strip() and not TOKEN_RE.fullmatch(token.strip()))):
            raise LogsError("bad_token", "token: printable characters, at most 2048")
        old = self._read()
        token = (token or "").strip() or old.get("token", "")
        if not token:
            raise LogsError("bad_token", "token: needed the first time")
        devices._write_json(_config_file(), {"url": url.strip().rstrip("/"), "user": user.strip(), "token": token})
        self.last_error = None
        self.ship_once()  # right away, so the app can say at once whether Loki took it
        return self.view()

    # Shipping ---------------------------------------------------------------------------------------------------

    @staticmethod
    def _journalctl(cursor):
        args = ["journalctl", "--user", "-o", "json", "--no-pager", "-n", str(BATCH)]
        for u in UNITS:
            args += ["-u", u]
        args += ["--after-cursor", cursor] if cursor else ["--since", FIRST_WINDOW]
        r = subprocess.run(args, capture_output=True, text=True, timeout=30)
        return r.stdout

    def _cursor(self):
        try:
            return _state_file().read_text().strip() or None
        except OSError:
            return None

    def _save_cursor(self, cursor):
        f = _state_file()
        f.parent.mkdir(parents=True, exist_ok=True)
        tmp = f.with_name(f.name + ".tmp")
        tmp.write_text(cursor)
        os.replace(tmp, f)

    def _streams(self, out):
        """Journal JSON lines -> (Loki streams by unit, last cursor)."""
        by_unit, last = {}, None
        for raw in out.splitlines():
            try:
                e = json.loads(raw)
            except ValueError:
                continue
            if not isinstance(e, dict):
                continue
            last = e.get("__CURSOR") or last
            msg = e.get("MESSAGE")
            if isinstance(msg, list):  # journald sends non-UTF-8 messages as byte lists
                msg = bytes(b for b in msg if isinstance(b, int) and 0 <= b < 256).decode("utf-8", "replace")
            if not isinstance(msg, str) or not msg.strip():
                continue
            ts = str(e.get("__REALTIME_TIMESTAMP") or int(self.now() * 1e6))
            unit = (e.get("_SYSTEMD_USER_UNIT") or e.get("USER_UNIT") or "claude-rc-web.service")
            unit = unit[:-len(".service")] if unit.endswith(".service") else unit
            by_unit.setdefault(unit, []).append([ts + "000", scrub(msg)])
        streams = [{"stream": {"service": "claude-rc", "host": self.host, "unit": u}, "values": v}
                   for u, v in by_unit.items()]
        return streams, last

    def ship_once(self):
        """One round; returns the number of lines Loki accepted."""
        with self.lock:
            cfg = self._read()
            if not (cfg.get("url") and cfg.get("token")):
                return 0
            try:
                out = self.journal(self._cursor())
            except (OSError, subprocess.SubprocessError):
                self._fail("the journal could not be read")
                return 0
            streams, last = self._streams(out)
            if not streams:
                if last:
                    self._save_cursor(last)
                return 0
            n = sum(len(s["values"]) for s in streams)
            status = self._push(cfg, {"streams": streams})
            if status is None or status == 429 or status >= 500:
                self._fail(f"Loki did not answer ({status})" if status else "Loki could not be reached")
                return 0  # keep the position: the same lines go next round
            if last:
                self._save_cursor(last)  # accepted, or refused for good: resending would fail the same way
            if status >= 400:
                self._fail({401: "Loki refused the user or token (401)", 403: "the token can't write logs (403)"}
                           .get(status, f"Loki refused the lines ({status})"))
                return 0
            self.last_push, self.last_error = self.now(), None
            self.shipped += n
            return n

    def _fail(self, sentence):
        if sentence != self.last_error:  # once per new problem, not every round
            print(f"claude-rc agent: logs: {sentence}", file=sys.stderr, flush=True)
        self.last_error = sentence

    @staticmethod
    def _push(cfg, payload):
        req = urllib.request.Request(cfg["url"] + "/loki/api/v1/push", data=json.dumps(payload).encode(),
                                     method="POST", headers={"Content-Type": "application/json"})
        if cfg.get("user"):
            auth = base64.b64encode(f"{cfg['user']}:{cfg['token']}".encode()).decode()
            req.add_header("Authorization", "Basic " + auth)
        else:
            req.add_header("Authorization", "Bearer " + cfg["token"])
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                return r.status
        except urllib.error.HTTPError as e:
            return e.code
        except (OSError, ValueError):
            return None

    def run(self):
        while True:
            try:
                self.ship_once()
            except Exception as e:  # shipping is a bonus: it must never take the agent down
                self._fail(f"shipping failed ({type(e).__name__})")
            self.wake.wait(INTERVAL)
            self.wake.clear()
