#!/usr/bin/env python3
"""Paired devices, one-time pairing codes and request signatures (standard library only).

Only the Benchyard app talks to the agent. It pairs once with a short-lived code that
`benchyard-agent pair` prints on the PC, handing the agent a random 32-byte secret; from then on every
request carries an HMAC-SHA256 signature made with that secret (see ../API.md, "Signing").

Files (both chmod 600, in ~/.config/claude-control/):
    devices.json   {"devices": {"<name>": {"secret": "<64 hex>", "paired": "...", "lastSeen": "..."}}}
    pairing.json   {"hash": "<sha256 of the code>", "expires": <unix>, "attempts": <n>}

Secrets and codes are never printed except the code by `pair`, and never logged.

Usage: devices.py pair | list | revoke NAME
"""
import hashlib
import hmac
import json
import os
import re
import secrets
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path

CODE_TTL = 300          # a pairing code works for 5 minutes,
CODE_ATTEMPTS = 5       # and is burnt after this many wrong guesses
MAX_SKEW = 60           # seconds between the phone's clock and this PC's
NONCE_TTL = 2 * MAX_SKEW + 10
NONCE_CACHE_MAX = 20000
NAME_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}")
SECRET_RE = re.compile(r"[0-9a-f]{64}")
NONCE_RE = re.compile(r"[A-Za-z0-9_-]{16,64}")
SIG_RE = re.compile(r"[0-9a-f]{64}")


def config_dir():
    base = os.environ.get("XDG_CONFIG_HOME") or str(Path.home() / ".config")
    return Path(base) / "claude-control"


def _now_iso():
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat()


def _read_json(path, default):
    try:
        data = json.loads(path.read_text())
        return data if isinstance(data, dict) else default
    except (OSError, ValueError):
        return default


def _write_json(path, data):
    """Atomic write, readable by this user only."""
    path.parent.mkdir(parents=True, exist_ok=True)
    os.chmod(path.parent, 0o700)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(data, f, indent=1)
    os.replace(tmp, path)


def signature(secret_hex, method, path, timestamp, nonce, body):
    """HMAC-SHA256 over METHOD \\n PATH \\n TIMESTAMP \\n NONCE \\n sha256hex(BODY), lowercase hex."""
    message = "\n".join([method.upper(), path, str(timestamp), nonce, hashlib.sha256(body).hexdigest()])
    return hmac.new(bytes.fromhex(secret_hex), message.encode(), hashlib.sha256).hexdigest()


class AuthError(Exception):
    """A request that isn't from a paired device. `code` is a stable token for the client."""

    def __init__(self, code, message, status=401):
        super().__init__(message)
        self.code, self.status = code, status


class DeviceStore:
    def __init__(self, path=None):
        self.path = path or config_dir() / "devices.json"
        self._lock = threading.Lock()

    def _load(self):
        devices = _read_json(self.path, {}).get("devices")
        return devices if isinstance(devices, dict) else {}

    def all(self):
        with self._lock:
            return self._load()

    def secret(self, name):
        d = self.all().get(name)
        s = d.get("secret") if isinstance(d, dict) else None
        return s if isinstance(s, str) and SECRET_RE.fullmatch(s) else None

    def add(self, name, secret_hex):
        """Pairs `name`; pairing a name again replaces its secret (the same phone, reinstalled)."""
        with self._lock:
            devices = self._load()
            devices[name] = {"secret": secret_hex, "paired": _now_iso(), "lastSeen": None}
            _write_json(self.path, {"devices": devices})

    def remove(self, name):
        with self._lock:
            devices = self._load()
            if devices.pop(name, None) is None:
                return False
            _write_json(self.path, {"devices": devices})
            return True

    def touch(self, name):
        """Records when a device was last seen, at most once a minute (to spare the disk)."""
        with self._lock:
            devices = self._load()
            d = devices.get(name)
            if not isinstance(d, dict):
                return
            last = d.get("lastSeen")
            try:
                if last and time.time() - datetime.fromisoformat(last).timestamp() < 60:
                    return
            except ValueError:
                pass
            d["lastSeen"] = _now_iso()
            _write_json(self.path, {"devices": devices})


class PairingCodes:
    """One code at a time: issuing a new one replaces the old. Single use, 5 minutes, 5 tries."""

    def __init__(self, path=None, clock=time.time):
        self.path = path or config_dir() / "pairing.json"
        self.clock = clock
        self._lock = threading.Lock()

    def issue(self):
        code = f"{secrets.randbelow(10 ** 6):06d}"
        with self._lock:
            _write_json(self.path, {"hash": hashlib.sha256(code.encode()).hexdigest(),
                                    "expires": int(self.clock()) + CODE_TTL, "attempts": 0})
        return code

    def redeem(self, code):
        """True once for the right code; a wrong one counts against the limit."""
        with self._lock:
            p = _read_json(self.path, None)
            if not p or not isinstance(code, str):
                return False
            if self.clock() > p.get("expires", 0) or p.get("attempts", 0) >= CODE_ATTEMPTS:
                self.path.unlink(missing_ok=True)
                return False
            given = hashlib.sha256(code.strip().encode()).hexdigest()
            if hmac.compare_digest(given, str(p.get("hash", ""))):
                self.path.unlink(missing_ok=True)
                return True
            p["attempts"] = p.get("attempts", 0) + 1
            if p["attempts"] >= CODE_ATTEMPTS:
                self.path.unlink(missing_ok=True)
            else:
                _write_json(self.path, p)
            return False


class Verifier:
    """Checks a signed request; remembers recent nonces so a captured request can't be replayed."""

    def __init__(self, store, clock=time.time):
        self.store, self.clock = store, clock
        self._nonces = {}
        self._lock = threading.Lock()

    def verify(self, method, path, headers, body):
        device = headers.get("X-CC-Device")
        ts, nonce, sig = headers.get("X-CC-Timestamp"), headers.get("X-CC-Nonce"), headers.get("X-CC-Signature")
        if not (device and ts and nonce and sig):
            raise AuthError("unsigned", "This needs a signed request from a paired Benchyard app.")
        secret_hex = self.store.secret(device)
        if not secret_hex:
            raise AuthError("unknown_device", "This device isn't paired (or was revoked). Pair it again.")
        if not ts.isdigit() or abs(self.clock() - int(ts)) > MAX_SKEW:
            raise AuthError("skew", f"The phone's clock is more than {MAX_SKEW} s off this PC's.")
        if not NONCE_RE.fullmatch(nonce) or not SIG_RE.fullmatch(sig):
            raise AuthError("bad_signature", "Malformed signature headers.")
        want = signature(secret_hex, method, path, ts, nonce, body)
        if not hmac.compare_digest(want, sig):
            raise AuthError("bad_signature", "Bad signature.")
        with self._lock:
            now = self.clock()
            for k in [k for k, t in self._nonces.items() if now - t > NONCE_TTL]:
                del self._nonces[k]
            if (device, nonce) in self._nonces:
                raise AuthError("replay", "This request was already used.")
            if len(self._nonces) >= NONCE_CACHE_MAX:
                raise AuthError("busy", "Too many requests; try again shortly.", status=429)
            self._nonces[(device, nonce)] = now
        self.store.touch(device)
        return device


def valid_name(name):
    return isinstance(name, str) and bool(NAME_RE.fullmatch(name))


def valid_secret(secret_hex):
    return isinstance(secret_hex, str) and bool(SECRET_RE.fullmatch(secret_hex))


def main(argv):
    cmd = argv[1] if len(argv) > 1 else "list"
    store = DeviceStore()
    if cmd == "pair":
        code = PairingCodes().issue()
        print(f"Pairing code: {code}")
        print(f"In the Benchyard app: Add Linux PC (Claude), enter this PC's name and the code.")
        print(f"It works once, for {CODE_TTL // 60} minutes. Running pair again replaces it.")
    elif cmd == "list":
        devices = store.all()
        if not devices:
            print("No paired devices. Pair one with: benchyard-agent pair")
        for name, d in sorted(devices.items()):
            d = d if isinstance(d, dict) else {}
            print(f"{name}\tpaired {d.get('paired') or '?'}\tlast seen {d.get('lastSeen') or 'never'}")
    elif cmd == "revoke":
        if len(argv) < 3:
            print("use: benchyard-agent devices revoke NAME", file=sys.stderr)
            return 1
        if not store.remove(argv[2]):
            print(f"No paired device named {argv[2]!r} (see: benchyard-agent devices list).", file=sys.stderr)
            return 1
        print(f"Revoked {argv[2]}; it can't reach this agent any more.")
    else:
        print("use: devices.py pair | list | revoke NAME", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
