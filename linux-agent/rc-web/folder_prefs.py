"""Which folders the app shows and pins (API.md "Folder preferences"), kept on the PC so every paired device agrees.

One small JSON file in the agent's config folder. Requests are *changes* (show, hide, pin, unpin), never a whole
replacement, and every change is read-modify-write under a file lock: two devices changing it at once both land.
The file is written atomically and readable by this user only. Hiding only changes what the apps show.
"""
import fcntl
import json
import os
import threading
from pathlib import Path

import devices

MAX_NAMES = 2000  # per list in a request, and per list kept
_THREAD_LOCK = threading.Lock()


class PrefsError(Exception):
    def __init__(self, code, message, status=400):
        super().__init__(message)
        self.code, self.status = code, status


def _file():
    return devices.config_dir() / "folder-prefs.json"


def _names(value):
    if not isinstance(value, list) or len(value) > MAX_NAMES or not all(isinstance(n, str) for n in value):
        raise PrefsError("bad_request", "folder lists must be lists of names")
    return list(dict.fromkeys(value))


def _read():
    try:
        data = json.loads(_file().read_text())
    except (OSError, ValueError):
        data = {}
    if not isinstance(data, dict):
        data = {}
    def lst(key):
        v = data.get(key)
        return [n for n in v if isinstance(n, str)][:MAX_NAMES] if isinstance(v, list) else []
    rev = data.get("revision")
    return {"configured": data.get("configured") is True, "shown": lst("shown"), "pinned": lst("pinned"),
            "revision": rev if isinstance(rev, int) and rev >= 0 else 0}


def _write(data):
    f = _file()
    f.parent.mkdir(parents=True, exist_ok=True)
    os.chmod(f.parent, 0o700)
    tmp = f.with_name(f".{f.name}.{os.getpid()}.{threading.get_ident()}")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as out:
        json.dump(data, out)
    os.replace(tmp, f)


class _Locked:
    """Exclusive across threads and processes (the CLI never writes it, but a second agent might)."""

    def __enter__(self):
        _THREAD_LOCK.acquire()
        self.fd = None
        try:
            f = _file()
            f.parent.mkdir(parents=True, exist_ok=True)
            os.chmod(f.parent, 0o700)
            self.fd = os.open(f.with_name(f.name + ".lock"), os.O_WRONLY | os.O_CREAT, 0o600)
            fcntl.flock(self.fd, fcntl.LOCK_EX)
        except BaseException:
            # A failure here must not leave the thread lock held: every later request would hang on it.
            if self.fd is not None:
                os.close(self.fd)
            _THREAD_LOCK.release()
            raise
        return self

    def __exit__(self, *exc):
        fcntl.flock(self.fd, fcntl.LOCK_UN)
        os.close(self.fd)
        _THREAD_LOCK.release()


def get(listed):
    """The preferences as the apps see them: only folders that exist, pinned ones always shown."""
    data = _read()
    shown = [n for n in data["shown"] if n in listed]
    pinned = [n for n in data["pinned"] if n in listed]
    shown += [n for n in pinned if n not in shown]
    return {"configured": data["configured"], "shown": shown, "pinned": pinned, "revision": data["revision"]}


def change(listed, req):
    """Applies one request's changes and returns the new preferences. Unknown names refuse the whole request.

    Keys, all optional lists of folder names: `init` (an object `{"shown": [...]}`, applied only while nobody has
    configured the view yet, so two devices doing the first-time choice don't fight), `show`, `hide` (also unpins),
    `pin` (also shows; order kept), `unpin`.
    """
    if not isinstance(req, dict):
        raise PrefsError("bad_request", "bad request")
    init = req.get("init")
    if init is not None and not isinstance(init, dict):
        raise PrefsError("bad_request", "init is an object")
    lists = {k: _names(req[k]) for k in ("show", "hide", "pin", "unpin") if k in req}
    init_shown = _names(init.get("shown", [])) if init else []
    for n in init_shown + [n for v in lists.values() for n in v]:
        if n not in listed:
            raise PrefsError("unknown_folder", "unknown folder")
    with _Locked():
        cur = _read()
        before = dict(cur)
        shown, pinned = list(cur["shown"]), list(cur["pinned"])
        if init is not None and not cur["configured"]:
            shown = shown + [n for n in init_shown if n not in shown]
            cur["configured"] = True
        shown = shown + [n for n in lists.get("show", []) if n not in shown]
        for n in lists.get("hide", []):
            shown = [s for s in shown if s != n]
            pinned = [p for p in pinned if p != n]
        for n in lists.get("pin", []):
            if n not in pinned:
                pinned.append(n)
            if n not in shown:
                shown.append(n)
        pinned = [p for p in pinned if p not in lists.get("unpin", [])]
        shown, pinned = shown[:MAX_NAMES], pinned[:MAX_NAMES]
        if (shown, pinned, cur["configured"]) != (before["shown"], before["pinned"], before["configured"]):
            _write({**cur, "shown": shown, "pinned": pinned, "revision": cur["revision"] + 1})
    return get(listed)


def note_created(name):
    """A folder just made from the app starts shown (every other new folder starts hidden)."""
    with _Locked():
        cur = _read()
        if name not in cur["shown"]:
            _write({**cur, "shown": cur["shown"] + [name], "revision": cur["revision"] + 1})
