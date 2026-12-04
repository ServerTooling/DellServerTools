"""Shared test setup: a throwaway HOME, fake claude-rc, and the agent on a random local port.

The server module reads its environment at import, so this must be imported before it.
"""
import json
import os
import secrets
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

AGENT = Path(__file__).resolve().parent.parent
TMP = Path(tempfile.mkdtemp(prefix="claude-agent-test-"))
HOME = TMP / "home"
ROOT = HOME / "repos"
for d in (ROOT / "myproject", ROOT / "other", ROOT / ".hidden", HOME / ".claude"):
    d.mkdir(parents=True, exist_ok=True)
(HOME / ".claude" / "settings.json").write_text(json.dumps({"model": "claude-sonnet-5-5", "effortLevel": "high"}))

# Stands in for claude-rc.sh: records its arguments; `check` reports "down" (exit 3), or "ok" while RC_UP exists.
FAKE_RC = TMP / "fake-claude-rc"
CALLS = TMP / "calls"
RC_UP = TMP / "rc-up"
FAKE_RC.write_text(f"""#!/usr/bin/env bash
echo "$*" >> {CALLS}
case "$1" in
  check) if [ -e {TMP / "rc-up"} ]; then echo ok; exit 0; fi; echo down; exit 3 ;;
  log) echo "line one"; echo "line two" ;;
  start) echo "claude-rc: did start"
    # Like claude-rc.sh: remembers a conversation to continue (the app's "Move to Remote Control") and runs.
    if [ -n "${{CLAUDE_RC_RESUME:-}}" ]; then
      echo "resume $CLAUDE_RC_RESUME" >> {CALLS}
      mkdir -p "$XDG_CACHE_HOME/claude-rc"
      echo "$CLAUDE_RC_RESUME" > "$XDG_CACHE_HOME/claude-rc/claude-rc-$(basename "$2").resume"
      touch {TMP / "rc-up"}
    fi ;;
  *) echo "claude-rc: did $1" ;;
esac
""")
FAKE_RC.chmod(0o755)

os.environ.update({
    "HOME": str(HOME),
    "RC_WEB_ROOTS": str(ROOT),
    "CLAUDE_RC_SCRIPT": str(FAKE_RC),
    "XDG_CACHE_HOME": str(HOME / ".cache"),
    "XDG_CONFIG_HOME": str(HOME / ".config"),
    "XDG_DATA_HOME": str(HOME / ".local" / "share"),
    # In-app chats run the scripted stand-in for Claude, without systemd scopes.
    "CLAUDE_BIN": str(AGENT / "tests" / "fake_claude.py"),
    "FAKE_CLAUDE_LOG": str(TMP / "fake-claude.log"),
    "CHAT_NO_SCOPE": "1",
    "CHAT_INTERRUPT_GRACE": "3",
})
sys.path.insert(0, str(AGENT / "rc-web"))

import devices  # noqa: E402
import server  # noqa: E402

OWNER = "owner@example.com"
server.Handler.log_message = lambda *args: None  # keep test output readable


def calls():
    try:
        return CALLS.read_text().splitlines()
    except OSError:
        return []


class Running:
    """The agent serving on 127.0.0.1:<random port> in a background thread."""

    def __init__(self):
        cfg = HOME / ".config" / "claude-control"
        self.store = devices.DeviceStore(cfg / "devices.json")
        self.codes = devices.PairingCodes(cfg / "pairing.json")
        self.srv = server.Agent(("127.0.0.1", 0), {OWNER}, self.store, self.codes)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()

    def request(self, method, path, body=None, headers=None, login=OWNER, raw=None):
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
        h = {"Tailscale-User-Login": login} if login else {}
        if method == "POST":
            h["X-Requested-With"] = "claude-rc-web"
            h["Content-Type"] = "application/json"
        h.update(headers or {})
        h = {k: v for k, v in h.items() if v is not None}
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", data=data, method=method, headers=h)
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.status, _decode(r.read())
        except urllib.error.HTTPError as e:
            with e:
                return e.code, _decode(e.read())

    def signed(self, method, path, body=None, device="Pixel-test", secret=None, ts=None, nonce=None, headers=None,
               sign_path=None, raw=None):
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else b"")
        ts = str(int(time.time()) if ts is None else ts)
        nonce = nonce or secrets.token_hex(16)
        sig = devices.signature(secret, method, sign_path or path, ts, nonce, data)
        h = {"X-CC-Device": device, "X-CC-Timestamp": ts, "X-CC-Nonce": nonce, "X-CC-Signature": sig}
        h.update(headers or {})
        return self.request(method, path, raw=data if method == "POST" else None, headers=h)


def _decode(data):
    try:
        return json.loads(data)
    except ValueError:
        return data.decode(errors="replace")
