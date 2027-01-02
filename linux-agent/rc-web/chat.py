"""In-app chats for server.py: which folders are in-app, the chats in them, their runners, events and files.

In-app chats run next to Remote Control (1.4.0+): a folder can have Remote Control running (claude-rc keeps
`claude remote-control` up; the Claude apps drive it) and any number of in-app chats (sessions) at once, each its
own Claude conversation, so two Claudes never write one conversation. ~/.config/claude-rc/in-app is the older
either/or mode (folders listed there have Remote Control off; `claude-rc start` refuses them); starting Remote
Control from the app clears it. ~/.config/claude-rc/archived-sessions lists conversations the user archived
(hidden from the sessions list, never deleted).

Each chat is a folder under ~/.cache/claude-rc/chats/<id>/ (mode 700):
  meta.json      id, folder, path, sessionId (Claude's conversation), started, title, created
  title          a name the user gave the chat before its conversation existed (1.6.0+; afterwards a rename is a
                 custom-title entry in Claude's own transcript, so `claude --resume` shows it too)
  events.jsonl   what the app shows, numbered by seq (written only by the runner)
  partial.json   the reply being typed now
  sock           the runner's socket (only while it runs)
  updated        a note for the runner the agent just restarted on its new code (it logs `status: updated`)
  files/<fileId>/<name>    uploads from the phone and files Claude shared
  uploads/<uploadId>.part  uploads still arriving

Nothing here passes request data to a shell; chat, upload and file ids are checked against fixed patterns.
"""
import fcntl
import json
import mimetypes
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path

import session_watch

HERE = Path(__file__).resolve().parent
CONFIG_DIR = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "claude-rc"
STATE_DIR = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "claude-rc"
CHATS = STATE_DIR / "chats"
IN_APP_FILE = CONFIG_DIR / "in-app"
ARCHIVED_FILE = CONFIG_DIR / "archived-sessions"

CHAT_ID = re.compile(r"[0-9a-f]{16}")
RUNS_FOLDER = ".runs"  # the hidden chats builds run in (runs.py): not listed, and no chat call reaches them
SESSION_ID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
MAX_SESSIONS = 200
FILE_ID = re.compile(r"[0-9a-f]{32}")
MSG_ID = re.compile(r"[A-Za-z0-9_-]{8,64}")
MAX_RUNNING = int(os.environ.get("CHAT_MAX_RUNNING", "4"))
# Kept in step with chat_runner.PERMISSION_MODES (a test checks): never bypassPermissions or dontAsk.
PERMISSION_MODES = ("default", "acceptEdits", "plan", "auto")
MAX_TEXT = 100_000
MAX_FILES_PER_MESSAGE = 10
MAX_UPLOAD = 200 * 1024 * 1024
MAX_CHUNK = 4 * 1024 * 1024
MAX_CHAT_BYTES = 2 * 1024 * 1024 * 1024
MAX_ALL_CHATS_BYTES = int(os.environ.get("CHAT_MAX_BYTES", str(10 * 1024 * 1024 * 1024)))
MAX_EVENTS_BYTES = 50 * 1024 * 1024
MIN_FREE_BYTES = 1024 * 1024 * 1024
STALE_UPLOAD = 24 * 3600
EVENTS_PAGE = 500
MAX_WAIT = 25
# How often a chat waiting to move to the agent's new code checks whether Claude is done.
REFRESH_EVERY = float(os.environ.get("CHAT_REFRESH_EVERY", "2"))
# A turn's last event younger than this (and no turn_end after it) means Claude may still be in it, e.g. a turn it
# started by itself when a background task finished: those count in no runner's `busy`.
QUIET_SECONDS = 120
OUTDATED = ("This chat is still on older code and will update when Claude finishes the current task.")


def _code_version(root=HERE.parent):
    """As chat_runner.code_version: the agent version this code came with."""
    try:
        return (Path(root) / "VERSION").read_text().strip()[:32] or "dev"
    except OSError:
        return "dev"


AGENT_VERSION = _code_version()


class ChatError(Exception):
    def __init__(self, status, code, message):
        super().__init__(message)
        self.status, self.code = status, code


# ---------------------------------------------------------------------- folder mode

def _read_lines(path):
    try:
        return [line for line in path.read_text().split("\n") if line.strip()]
    except OSError:
        return []


def in_app(path):
    return str(Path(path).resolve()) in _read_lines(IN_APP_FILE)


def set_in_app(path, on):
    p = str(Path(path).resolve())
    lines = [line for line in _read_lines(IN_APP_FILE) if line != p]
    if on:
        lines.append(p)
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    tmp = IN_APP_FILE.with_name("in-app.tmp")
    tmp.write_text("".join(line + "\n" for line in lines))
    os.replace(tmp, IN_APP_FILE)


def trusted(path):
    """Has the user accepted Claude's folder trust prompt here (or for a parent)? Headless Claude doesn't ask, and
    would run the folder's hooks and MCP servers, so in-app chats only run where the user already trusts Claude."""
    try:
        projects = json.loads((Path.home() / ".claude.json").read_text()).get("projects") or {}
    except (OSError, ValueError, AttributeError):
        return False
    p = Path(path).resolve()
    for candidate in (p, *p.parents):
        entry = projects.get(str(candidate))
        if isinstance(entry, dict) and entry.get("hasTrustDialogAccepted"):
            return True
    return False


def trust(path):
    """Records the user's yes to Claude's folder trust question, asked in the app instead of in a terminal. It goes
    where Claude keeps its own answer (projects[<folder>].hasTrustDialogAccepted in ~/.claude.json, the setting
    Claude's own messages point to), so Claude, Remote Control and in-app chats all see the folder as trusted.
    Claude rewrites that file itself, so a write that a Claude process overwrote at the same moment is tried again.
    True once the answer is on disk. The home folder is refused: Claude never records trust for it."""
    p = Path(path).resolve()
    if p == Path.home().resolve():
        return False
    f = Path.home() / ".claude.json"
    for attempt in range(5):
        if attempt:
            time.sleep(0.2 * attempt)
        try:
            data = json.loads(f.read_text())
        except FileNotFoundError:
            data = {}
        except (OSError, ValueError):
            continue  # Claude may be halfway through writing it: never replace a file that can't be read
        if not isinstance(data, dict):
            return False
        projects = data.get("projects")
        if not isinstance(projects, dict):
            projects = data["projects"] = {}
        entry = projects.get(str(p))
        if not isinstance(entry, dict):
            entry = projects[str(p)] = {}
        entry["hasTrustDialogAccepted"] = True
        try:
            mode = f.stat().st_mode & 0o777
        except OSError:
            mode = 0o600
        tmp = f.with_name(f".claude.json.benchyard-{os.getpid()}")
        try:
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
            with os.fdopen(fd, "w") as out:
                json.dump(data, out, indent=2)
            os.replace(tmp, f)
        except OSError:
            tmp.unlink(missing_ok=True)
            continue
        time.sleep(0.3)  # a Claude process that read the file before our write would save its copy about now
        if trusted(p):
            return True
    return False


def project_dir(path):
    """Where Claude Code keeps a folder's conversations: every non-alphanumeric character of the path becomes "-"."""
    return Path.home() / ".claude" / "projects" / re.sub(r"[^A-Za-z0-9]", "-", str(Path(path).resolve()))


def latest_conversation(path, skip=()):
    """The id of the newest Claude conversation in a folder (what `claude --continue` would pick), or None.
    `skip`: conversation ids to pass over (archived ones: continuing the folder must not reopen them)."""
    d = project_dir(path)
    try:
        files = [f for f in d.glob("*.jsonl") if f.is_file()]
    except OSError:
        return None
    files.sort(key=lambda f: f.stat().st_mtime, reverse=True)
    for f in files:
        try:
            sid = str(uuid.UUID(f.stem))
        except ValueError:
            continue
        if sid not in skip:
            return sid
    return None


# ---------------------------------------------------------------------- chats

def chat_dir(chat_id):
    if not isinstance(chat_id, str) or not CHAT_ID.fullmatch(chat_id):
        raise ChatError(400, "unknown_chat", "unknown chat")
    d = CHATS / chat_id
    if not (d / "meta.json").is_file():
        raise ChatError(404, "unknown_chat", "unknown chat")
    return d


def read_meta(d):
    return json.loads((d / "meta.json").read_text())


def _write_json(path, obj):
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(obj, indent=1))
    os.replace(tmp, path)


def create_chat(folder, path, continue_last=True, session=None):
    """A new chat: on `session` (an existing conversation), on the folder's newest one, or on a new one."""
    CHATS.mkdir(parents=True, exist_ok=True)
    os.chmod(CHATS, 0o700)
    chat_id = secrets.token_hex(8)
    d = CHATS / chat_id
    d.mkdir(mode=0o700)
    prev = session or (latest_conversation(path, archived_sessions()) if continue_last else None)
    meta = {"id": chat_id, "folder": folder, "path": str(path), "sessionId": prev or str(uuid.uuid4()),
            "started": bool(prev), "continued": bool(prev), "title": "", "created": int(time.time())}
    _write_json(d / "meta.json", meta)
    (d / "events.jsonl").touch(mode=0o600)
    return meta


def all_chats():
    out = []
    try:
        dirs = [d for d in CHATS.iterdir() if CHAT_ID.fullmatch(d.name)]
    except OSError:
        return out
    for d in dirs:
        try:
            out.append((d, read_meta(d)))
        except (OSError, ValueError):
            continue
    return out


def folder_chat_dir(folder, chat_id):
    """The chat's folder if it exists and belongs to `folder`, else None (another folder's chat id opens nothing)."""
    try:
        d = chat_dir(chat_id)
        return d if read_meta(d).get("folder") == folder else None
    except (ChatError, OSError, ValueError):
        return None


def mark_opened(d):
    """Remembers that the app opened this chat (a separate file: the runner owns meta.json)."""
    p = d / "opened"
    p.touch(mode=0o600)
    t = time.time_ns()  # exact: the file system's own clock can be coarser than quick switches
    os.utime(p, ns=(t, t))


def _mtime(p, default=0):
    try:
        return int(p.stat().st_mtime)
    except OSError:
        return default


def released(d):
    """Moved to Remote Control: the chat's conversation goes on there (Remote Control resumes it), so the chat no
    longer holds it until the app opens the chat again. (A separate file: the runner owns meta.json.)"""
    return (d / "released").exists()


def set_released(d, on):
    if on:
        (d / "released").touch(mode=0o600)
    else:
        (d / "released").unlink(missing_ok=True)


def rc_resume_session(path):
    """The conversation Remote Control was told to resume in this folder (claude-rc.sh keeps it), or None."""
    name = "claude-rc-" + re.sub(r"[^A-Za-z0-9._\n-]", "_", Path(path).name)
    try:
        sid = (STATE_DIR / f"{name}.resume").read_text().strip()
    except OSError:
        return None
    return sid if SESSION_ID.fullmatch(sid) else None


def forget_rc_resume(path, session):
    """Remote Control stops continuing `session` on restarts (claude-rc.sh's .resume file), e.g. once it's archived:
    resuming it with --remote-control can bring it back in the Claude app too."""
    if rc_resume_session(path) == session:
        name = "claude-rc-" + re.sub(r"[^A-Za-z0-9._\n-]", "_", Path(path).name)
        (STATE_DIR / f"{name}.resume").unlink(missing_ok=True)


CLOUD_ENDED_FILE = CONFIG_DIR / "cloud-ended-seen"
# What Claude Code writes into a transcript when the Claude app ended or archived a Remote Control conversation.
CLOUD_ENDED_CODE = "(code 4090)"
_cloud_cache = {}  # transcript path -> ((mtime, size), marker uuid or None)
_cloud_lock = threading.Lock()  # folder statuses are read in parallel, and every sweep rewrites the same files


def cloud_end_marker(path, session):
    """The uuid of the entry saying the Claude app ended or archived this conversation ("Remote Control disconnected
    ... (code 4090)"), when nothing was said in it since; else None. Only the transcript's tail is read, once per
    change."""
    f = project_dir(path) / f"{session}.jsonl"
    try:
        st = f.stat()
    except OSError:
        return None
    key = (st.st_mtime_ns, st.st_size)
    hit = _cloud_cache.get(str(f))
    if hit and hit[0] == key:
        return hit[1]
    marker = None
    for o in session_watch.tail_objects(f):
        kind = o.get("type")
        content = o.get("content")
        if kind == "system" and isinstance(content, str) and CLOUD_ENDED_CODE in content:
            marker = str(o.get("uuid") or o.get("timestamp") or "4090")
        elif kind in ("user", "assistant") and not o.get("isMeta") and not o.get("isSidechain"):
            marker = None  # someone wrote in it again (here or after unarchiving it in the Claude app)
    _cloud_cache[str(f)] = (key, marker)
    return marker


def sweep_cloud_ended(path, sessions):
    """Conversations the Claude app ended or archived are archived here too, once per time it happened (so opening one
    again in Benchyard keeps it open), and Remote Control stops continuing them on restarts. Returns the ids archived."""
    with _cloud_lock:
        return _sweep(path, sessions)


def _sweep(path, sessions):
    seen = set(_read_lines(CLOUD_ENDED_FILE))
    done = []
    for sid in sessions:
        m = cloud_end_marker(path, sid)
        if not m or f"{sid} {m}" in seen:
            continue
        seen.add(f"{sid} {m}")
        set_archived(sid, True)
        forget_rc_resume(path, sid)
        done.append(sid)
    if done:
        CONFIG_DIR.mkdir(parents=True, exist_ok=True)
        tmp = CLOUD_ENDED_FILE.with_name("cloud-ended-seen.tmp")
        tmp.write_text("".join(line + "\n" for line in sorted(seen)))
        os.chmod(tmp, 0o600)
        os.replace(tmp, CLOUD_ENDED_FILE)
    return done


def last_used(d):
    """When the app last opened the chat or sent to it, in ns (seconds tie when sessions are switched quickly).
    Claude's own events don't count: a chat finishing in the background doesn't become "the one used last"."""
    for name in ("opened", "meta.json"):
        try:
            return (d / name).stat().st_mtime_ns if name == "opened" else read_meta(d).get("created", 0) * 10**9
        except (OSError, ValueError):
            continue
    return 0


def given_title(d):
    try:
        return " ".join((d / "title").read_text().split())[:MAX_TITLE]
    except OSError:
        return ""


def set_given_title(d, title):
    tmp = d / "title.tmp"
    tmp.write_text(title)
    os.chmod(tmp, 0o600)
    os.replace(tmp, d / "title")


def chat_title(d, meta):
    """A renamed conversation's name (from Claude's transcript, so a /rename in a terminal counts too), else the
    name given before the conversation existed, else the chat's first prompt."""
    sid = meta.get("sessionId")
    custom = ""
    if isinstance(sid, str) and SESSION_ID.fullmatch(sid) and isinstance(meta.get("path"), str):
        custom = conversation_titles(project_dir(meta["path"]) / f"{sid}.jsonl")[1]
    return custom or given_title(d) or meta.get("title") or ""


def chat_summary(d, meta, ping=True, hidden=None):
    hidden = archived_sessions() if hidden is None else hidden
    updated = _mtime(d / "events.jsonl", meta.get("created", 0))
    st = runner_state(d) if ping else {"running": False, "busy": False}
    return {"id": meta["id"], "folder": meta["folder"], "session": meta.get("sessionId"), "title": chat_title(d, meta),
            "created": meta.get("created", 0), "updated": updated, "lastUsed": last_used(d) // 10**9,
            "continued": bool(meta.get("continued")),
            "archived": meta.get("sessionId") in hidden, "movedToRemoteControl": released(d),
            "permissionMode": meta.get("permissionMode") if meta.get("permissionMode") in PERMISSION_MODES else "default",
            **st}


def list_chats(folder=None, ping=True):
    hidden = archived_sessions()
    chats = [chat_summary(d, m, ping, hidden) for d, m in all_chats()
             if m.get("folder") != RUNS_FOLDER and (folder is None or m.get("folder") == folder)]
    return sorted(chats, key=lambda c: c["updated"], reverse=True)


def delete_chat(chat_id):
    d = chat_dir(chat_id)
    stop_runner(d)
    shutil.rmtree(d, ignore_errors=True)


# ---------------------------------------------------------------------- sessions (every conversation in a folder)

_titles = {}  # file -> (mtime_ns, title, custom title)
MAX_TITLE = 80
TITLE_HEAD = 512 * 1024
TITLE_TAIL = 256 * 1024  # a rename is appended, so a long conversation's custom title is near the end


def _text_of(content):
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return " ".join(b.get("text", "") for b in content if isinstance(b, dict) and b.get("type") == "text")
    return ""


def conversation_title(f):
    return conversation_titles(f)[0]


def _title_entries(f):
    with open(f, "rb") as fh:
        head = fh.read(TITLE_HEAD)
        size = fh.seek(0, os.SEEK_END)
        tail = b""
        if size > TITLE_HEAD:
            fh.seek(max(TITLE_HEAD, size - TITLE_TAIL))
            tail = fh.read(TITLE_TAIL).split(b"\n", 1)[-1]  # drop the line the seek cut
    for line in (head + b"\n" + tail).split(b"\n"):
        try:
            e = json.loads(line)
        except ValueError:
            continue
        if isinstance(e, dict):
            yield e


def conversation_titles(f):
    """A conversation's title as `claude --resume` shows it: its custom (latest rename) or summary title, else its
    first prompt (without this app's [Voice mode …]/[Typed mode …] line); and the custom title alone. Reads only
    the start and the end of the file; cached by mtime."""
    try:
        mtime = f.stat().st_mtime_ns
    except OSError:
        return "", ""
    hit = _titles.get(f)
    if hit and hit[0] == mtime:
        return hit[1], hit[2]
    custom = summary = first = ""
    try:
        for e in _title_entries(f):
            if e.get("type") == "custom-title" and isinstance(e.get("customTitle"), str):
                custom = e["customTitle"]
            elif e.get("type") == "summary" and isinstance(e.get("summary"), str):
                summary = summary or e["summary"]
            elif not first and e.get("type") == "user" and not e.get("isMeta") and not e.get("isSidechain"):
                text = _text_of((e.get("message") or {}).get("content")).strip()
                if text.startswith("[") and "mode" in text.split("\n", 1)[0]:
                    text = text.split("\n", 1)[1].strip() if "\n" in text else ""
                if text and not text.startswith("<"):
                    first = text
    except OSError:
        return "", ""
    custom = " ".join(custom.split())[:MAX_TITLE]
    title = custom or " ".join((summary or first).split())[:MAX_TITLE]
    _titles[f] = (mtime, title, custom)
    return title, custom


def clean_title(title):
    """A name for a session: one line of at most MAX_TITLE characters, no control characters; None if unusable."""
    if not isinstance(title, str):
        return None
    t = " ".join(title.split())
    if not t or len(t) > MAX_TITLE or any(ord(c) < 32 or 0x7f <= ord(c) < 0xa0 for c in t):
        return None
    return t


def rename_session(path, session, title, chat_dir_=None):
    """Names a conversation: a custom-title entry appended to Claude's transcript (what Claude Code's /rename
    writes, so `claude --resume` and Remote Control's list show it), or, for an app chat whose conversation
    doesn't exist yet, a title file in the chat's folder."""
    f = project_dir(path) / f"{session}.jsonl"
    if f.is_file():
        line = json.dumps({"type": "custom-title", "customTitle": title, "sessionId": session}) + "\n"
        # One O_APPEND write: Claude may be appending to the same file, and whole lines never interleave.
        fd = os.open(f, os.O_WRONLY | os.O_APPEND)
        try:
            os.write(fd, line.encode())
        finally:
            os.close(fd)
        _titles.pop(f, None)
    if chat_dir_ is not None:
        set_given_title(chat_dir_, title)


def archived_sessions():
    return set(_read_lines(ARCHIVED_FILE))


def set_archived(session, on):
    ids = archived_sessions()
    ids.discard(session)
    if on:
        ids.add(session)
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    tmp = ARCHIVED_FILE.with_name("archived-sessions.tmp")
    tmp.write_text("".join(i + "\n" for i in sorted(ids)))
    os.chmod(tmp, 0o600)
    os.replace(tmp, ARCHIVED_FILE)


def folder_chats_by_session(folder):
    return {m.get("sessionId"): (d, m) for d, m in all_chats() if m.get("folder") == folder}


def conversation_ids(path):
    """The ids of the folder's conversation files."""
    try:
        return [f.stem for f in project_dir(path).glob("*.jsonl") if SESSION_ID.fullmatch(f.stem) and f.is_file()]
    except OSError:
        return []


def conversation_exists(path, session):
    return isinstance(session, str) and bool(SESSION_ID.fullmatch(session)) and \
        (project_dir(path) / f"{session}.jsonl").is_file()


def list_sessions(folder, path, archived=False, rc_session=None):
    """Every Claude conversation in the folder (Remote Control, terminal and in-app ones), newest first: what
    `claude --resume` lists, plus the app's chats that have no conversation file yet. With `archived`, only the
    archived ones."""
    files = {}
    try:
        for f in project_dir(path).glob("*.jsonl"):
            if SESSION_ID.fullmatch(f.stem) and f.is_file():
                files[f.stem] = f
    except OSError:
        pass
    chats = folder_chats_by_session(folder)
    hidden = archived_sessions()
    out = []
    for sid in set(files) | {k for k in chats if isinstance(k, str)}:
        if (sid in hidden) != archived:
            continue
        f = files.get(sid)
        updated = _mtime(f) if f else 0
        item = {"session": sid, "title": conversation_title(f) if f else "", "updated": updated,
                "archived": sid in hidden, "chat": None, "running": False, "busy": False,
                "remoteControl": sid == rc_session}
        if sid in chats:
            d, m = chats[sid]
            c = chat_summary(d, m, hidden=hidden)
            item.update(chat=c["id"], running=c["running"], busy=c["busy"], title=c["title"] or item["title"],
                        updated=max(updated, c["updated"]))
        out.append(item)
    out.sort(key=lambda i: i["updated"], reverse=True)
    return out[:MAX_SESSIONS]


# ---------------------------------------------------------------------- runners

def call(d, req, timeout=10):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    with s:
        s.connect(str(d / "sock"))
        s.sendall((json.dumps(req) + "\n").encode())
        buf = b""
        while not buf.endswith(b"\n"):
            chunk = s.recv(65536)
            if not chunk:
                break
            buf += chunk
    return json.loads(buf or b"{}")


def runner_info(d):
    """The runner's ping answer, or None when it isn't running."""
    try:
        return call(d, {"op": "ping"}, timeout=2)
    except (OSError, ValueError):
        return None


def runner_state(d):
    r = runner_info(d)
    return {"running": r is not None, "busy": bool(r and r.get("busy"))}


def running_count():
    return sum(1 for d, m in all_chats() if not _reserved(m) and runner_state(d)["running"])


def _reserved(meta):
    """The Home assistant and quick questions (assistant.py): outside MAX_RUNNING, so they open however busy the
    project chats are, and never put one of those to sleep."""
    return str(meta.get("folder") or "").startswith(".")


_spawn_lock = threading.Lock()


def runner_argv(d):
    argv = [sys.executable, "-I", str(HERE / "chat_runner.py"), str(d)]
    # Its own systemd user scope, like Remote Control sessions: it survives the agent restarting or updating.
    if os.environ.get("CHAT_NO_SCOPE") != "1" and shutil.which("systemd-run"):
        ok = subprocess.run(["systemctl", "--user", "show-environment"], capture_output=True).returncode == 0
        if ok:
            argv = ["systemd-run", "--user", "--scope", "--quiet", "--collect",
                    f"--unit=claude-chat-{d.name}-{int(time.time())}", "--", *argv]
    return argv


def ensure_runner(d, env):
    """A runner for the chat, on the agent's current code when it can be: one left on older code by an update is
    restarted now if it's idle, else as soon as it is (see refresh_runner)."""
    global _env
    _env = env
    info = runner_info(d)
    if info is not None:
        if info.get("version") != AGENT_VERSION:
            refresh_runner(d, env)
        return
    with _spawn_lock:
        _spawn(d, env)


def _spawn(d, env):
    """Starts the chat's runner unless it runs. Call with _spawn_lock held."""
    if runner_state(d)["running"]:
        return
    if not _reserved(read_meta(d)) and running_count() >= MAX_RUNNING:
        _make_room()
    log = open(d / "runner.log", "ab")
    subprocess.Popen(runner_argv(d), env=env, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                     start_new_session=True, cwd=str(d))
    log.close()
    for _ in range(100):
        if runner_state(d)["running"]:
            return
        time.sleep(0.1)
    raise ChatError(503, "runner_failed", "The chat couldn't start on the PC (see runner.log in its chat folder).")


# ---------------------------------------------------------------------- runners left on older code
#
# A runner keeps the code it started with, so after the agent updates, chats opened before it still run the old
# chat_runner.py, and ops it doesn't know fail. Each is restarted on the current code once it is idle: the
# conversation carries on with --resume, as after any wake. Restarting while Claude works would end its turn, and
# its background helpers (which die with Claude) with it, so a busy runner is only marked and restarted the moment
# it is idle.

_env = None                   # the environment runners start in (server.ENV), from the last ensure_runner/refresh_all
_chat_locks = {}
_chat_locks_lock = threading.Lock()
_watching = set()


def _chat_lock(d):
    """Serializes requests to one chat with its restart, so a message never lands in a runner being replaced."""
    with _chat_locks_lock:
        return _chat_locks.setdefault(d.name, threading.RLock())


def _events_backwards(d, chunk=65536):
    """The chat's events, newest first (reads events.jsonl from its end)."""
    try:
        f = open(d / "events.jsonl", "rb")
    except OSError:
        return
    with f:
        end = f.seek(0, os.SEEK_END)
        rest = b""
        while end > 0:
            start = max(0, end - chunk)
            f.seek(start)
            lines = (f.read(end - start) + rest).split(b"\n")
            rest = lines.pop(0) if start > 0 else b""
            for line in reversed(lines):
                if line.strip():
                    try:
                        yield json.loads(line)
                    except ValueError:
                        continue
            end = start


def _log_quiet(d, now=None):
    """(no turn in progress by the log, background tasks running by the log). An older runner reports neither
    in its ping: the last `background` event since it started tells what runs, and a last event that belongs in a
    turn (with no turn_end after it) means Claude may be in one it started by itself."""
    now = time.time() if now is None else now
    quiet, background, first = True, 0, True
    for e in _events_backwards(d):
        t = e.get("type")
        if first:
            first = False
            if t in ("user", "assistant", "tool", "tool_done", "permission", "permission_answer", "file", "background") \
                    and now - float(e.get("t") or 0) < QUIET_SECONDS:
                quiet = False
        if t == "background":
            background = int(e.get("count") or 0)
            break
        if t == "status" and e.get("state") == "ready":
            break  # this runner started with none
    return quiet, background


def runner_idle(d, info):
    """No turn running or queued, no open permission question, no background task, and no turn Claude started
    by itself in progress (the conditions chat_runner.idle_watch and restart_if_idle use, read from outside)."""
    if info is None or info.get("busy") or info.get("asks") or info.get("queued"):
        return False
    quiet, logged_background = _log_quiet(d)
    background = info.get("background", logged_background)
    return quiet and not background and not (d / "partial.json").exists()


def _lock_free(d, timeout=5):
    """Waits for the old runner to let go of runner.lock (it exits just after its socket goes)."""
    deadline = time.time() + timeout
    while True:
        try:
            with open(d / "runner.lock", "a") as f:
                fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.flock(f, fcntl.LOCK_UN)
            return True
        except OSError:
            if time.time() > deadline:
                return False
            time.sleep(0.05)


def refresh_runner(d, env=None, watch=True):
    """Restarts the chat's runner on the current code if it runs older code and is idle; if it's busy, keeps
    watching (unless `watch` is false) and restarts it once it's idle. Returns True when the runner (if any) is on
    the current code now."""
    env = env or _env
    with _chat_lock(d):
        info = runner_info(d)
        if info is None or info.get("version") == AGENT_VERSION or read_meta(d).get("folder") == RUNS_FOLDER:
            return True  # a build keeps its runner to the end: runs.py stops it when it is over
        if env is None or not runner_idle(d, info):
            if watch:
                _watch(d)
            return False
        old = info.get("version")  # none: from before runners said
        stop_runner(d)
        if runner_state(d)["running"] or not _lock_free(d):
            if watch:
                _watch(d)
            return False
        _write_json(d / "updated", {"from": old} if old else {})
        with _spawn_lock:
            _spawn(d, env)
        return True


def _watch(d):
    """Checks the chat every REFRESH_EVERY s until its runner is on the current code (or gone)."""
    with _chat_locks_lock:
        if d.name in _watching:
            return
        _watching.add(d.name)

    def loop():
        try:
            while True:
                time.sleep(REFRESH_EVERY)
                try:
                    if refresh_runner(d, watch=False):
                        return
                except ChatError:
                    return  # the new runner didn't start: the next request starts one (and says why if it can't)
        finally:
            with _chat_locks_lock:
                _watching.discard(d.name)
    threading.Thread(target=loop, daemon=True).start()


def refresh_all(env):
    """After the agent starts: every chat still running older code moves to this code now or once it's idle."""
    global _env
    _env = env
    for d, _ in all_chats():
        info = runner_info(d)
        if info is not None and info.get("version") != AGENT_VERSION:
            try:
                refresh_runner(d, env)
            except ChatError:
                pass


def watch_if_outdated(d, info):
    if info is not None and info.get("version") != AGENT_VERSION:
        _watch(d)


def _op(d, req, env):
    """One op on the chat's runner (started if need be, on current code when it can be). An op the runner doesn't
    know means it's older code: it is restarted if idle and the op tried once more, else `runner_outdated`."""
    with _chat_lock(d):
        ensure_runner(d, env)
        r = _runner_call(d, req)
        if r.get("ok") or r.get("error") != "unknown op":
            return r
        if refresh_runner(d, env):
            ensure_runner(d, env)
            r = _runner_call(d, req)
            if r.get("ok") or r.get("error") != "unknown op":
                return r
    _watch(d)
    raise ChatError(409, "runner_outdated", OUTDATED)


def _make_room():
    """At the limit, puts the longest-unused idle chat to sleep (it wakes with its next message, same conversation),
    so opening another session never fails while some chat isn't working."""
    idle = []
    for d, m in all_chats():
        if _reserved(m):
            continue
        st = runner_state(d)
        if st["running"] and not st["busy"]:
            idle.append((last_used(d), d))
    if not idle:
        raise ChatError(429, "too_many_chats",
                        f"{MAX_RUNNING} chats are working on this PC right now; wait for one to finish.")
    stop_runner(min(idle, key=lambda t: t[0])[1])


def stop_runner(d):
    try:
        call(d, {"op": "stop"}, timeout=5)
    except (OSError, ValueError):
        return
    for _ in range(100):
        if not runner_state(d)["running"]:
            return
        time.sleep(0.1)


def stop_folder_runners(folder):
    for d, m in all_chats():
        if m.get("folder") == folder:
            stop_runner(d)


# ---------------------------------------------------------------------- commands

def send(chat_id, req, env):
    d = chat_dir(chat_id)
    mid, text, voice, files = req.get("id"), req.get("text"), req.get("voice", False), req.get("files", [])
    if not isinstance(mid, str) or not MSG_ID.fullmatch(mid):
        raise ChatError(400, "bad_request", "id: 8-64 characters of A-Z a-z 0-9 _ -")
    if not isinstance(text, str) or len(text) > MAX_TEXT:
        raise ChatError(400, "bad_request", f"text: a string of at most {MAX_TEXT} characters")
    if not isinstance(voice, bool):
        raise ChatError(400, "bad_request", "voice must be true or false")
    if not isinstance(files, list) or len(files) > MAX_FILES_PER_MESSAGE:
        raise ChatError(400, "bad_request", f"files: a list of at most {MAX_FILES_PER_MESSAGE} file ids")
    attached = []
    for fid in files:
        f = file_info(d, fid)
        if not f:
            raise ChatError(400, "unknown_file", "unknown file id (upload it first)")
        attached.append(f)
    if not text.strip() and not attached:
        raise ChatError(400, "bad_request", "empty message")
    try:
        if (d / "events.jsonl").stat().st_size > MAX_EVENTS_BYTES:
            raise ChatError(507, "chat_full", "This chat's history is full; start a new chat.")
    except OSError:
        pass
    r = _op(d, {"op": "send", "id": mid, "text": text, "voice": voice, "files": attached}, env)
    mark_opened(d)
    if not r.get("ok"):
        raise ChatError(409, r.get("code") or "busy", r.get("error") or "the chat is busy; try again")
    return {"ok": True, "duplicate": bool(r.get("duplicate")), "seq": r.get("seq")}


# Kept in step with chat_runner.REACTIONS (a test checks).
REACTIONS = ("👍", "❤️", "✅", "😂", "🙏", "🚀", "👎")


def react(chat_id, req, env):
    """An emoji on one of Claude's messages (`seq` of an assistant event), replacing any before; null removes it.
    The runner owns the event log, so it checks the message and decides whether the reaction answers Claude."""
    d = chat_dir(chat_id)
    seq, emoji = req.get("seq"), req.get("emoji")
    if emoji == "\u2764":  # a heart without its emoji variation selector is the same heart
        emoji = "❤️"
    if emoji is not None and emoji not in REACTIONS:
        raise ChatError(400, "bad_request", "emoji: one of " + " ".join(REACTIONS) + " or null")
    if not isinstance(seq, int) or isinstance(seq, bool) or seq < 1:
        raise ChatError(400, "bad_request", "seq: the seq of one of Claude's messages")
    if "emoji" not in req:
        raise ChatError(400, "bad_request", "emoji is required (null removes the reaction)")
    r = _op(d, {"op": "react", "seq": seq, "emoji": emoji}, env)
    mark_opened(d)
    if not r.get("ok"):
        code = r.get("code") or "bad_request"
        raise ChatError(404 if code == "unknown_message" else 409 if code == "stopping" else 400, code,
                        r.get("error") or "couldn't react")
    return {"ok": True, "answer": bool(r.get("answer")), "seq": r.get("seq")}


def _runner_call(d, req):
    try:
        return call(d, req)
    except (OSError, ValueError):
        raise ChatError(503, "runner_failed", "The chat on the PC didn't answer; try again.")


def set_permission_mode(chat_id, req, env):
    """The chat's permission mode, picked in the app like the Claude app's mode sheet. Only PERMISSION_MODES:
    never a mode that skips the checks (bypassPermissions, dontAsk)."""
    d = chat_dir(chat_id)
    mode = req.get("mode")
    if mode not in PERMISSION_MODES:
        raise ChatError(400, "bad_request", "mode: one of " + ", ".join(PERMISSION_MODES))
    r = _op(d, {"op": "mode", "mode": mode}, env)  # the runner owns meta.json and the event log while it runs
    if not r.get("ok"):
        raise ChatError(400, "bad_request", r.get("error") or "couldn't change the mode")
    return {"ok": True, "mode": mode}


def interrupt(chat_id):
    d = chat_dir(chat_id)
    if not runner_state(d)["running"]:
        return {"ok": True, "busy": False}
    return _runner_call(d, {"op": "interrupt"})


def answer_permission(chat_id, req):
    d = chat_dir(chat_id)
    pid, allow = req.get("id"), req.get("allow")
    if not isinstance(pid, str) or not re.fullmatch(r"[0-9a-f]{16}", pid) or not isinstance(allow, bool):
        raise ChatError(400, "bad_request", "id and allow (true/false) are required")
    if not runner_state(d)["running"]:
        raise ChatError(409, "already_answered", "That question is gone (the chat stopped).")
    r = _runner_call(d, {"op": "permission", "id": pid, "allow": allow})
    if not r.get("ok"):
        raise ChatError(409, "already_answered", "That question was already answered.")
    return {"ok": True}


def stop(chat_id):
    stop_runner(chat_dir(chat_id))
    return {"ok": True}


# ---------------------------------------------------------------------- events

class EventIndex:
    """Byte offsets of every 64th event per chat, so a long poll never rereads a whole history."""

    def __init__(self):
        self.lock = threading.Lock()
        self.idx = {}   # chat id -> (scanned_bytes, last_seq, [(seq, offset)])

    def offset_before(self, d, after):
        path = d / "events.jsonl"
        with self.lock:
            scanned, last, marks = self.idx.get(d.name, (0, 0, []))
            try:
                size = path.stat().st_size
            except OSError:
                return 0
            if size < scanned:
                scanned, last, marks = 0, 0, []
            if size > scanned:
                with open(path, "rb") as f:
                    f.seek(scanned)
                    pos = scanned
                    for line in f:
                        if not line.endswith(b"\n"):
                            break
                        try:
                            seq = int(json.loads(line).get("seq", 0))
                        except ValueError:
                            seq = last
                        if seq % 64 == 1 or not marks:
                            marks.append((seq, pos))
                        last = seq
                        pos += len(line)
                    scanned = pos
                self.idx[d.name] = (scanned, last, marks)
            best = 0
            for seq, off in marks:
                if seq <= after + 1:
                    best = off
                else:
                    break
            return best


INDEX = EventIndex()


def read_events(d, after, limit=EVENTS_PAGE):
    out = []
    path = d / "events.jsonl"
    try:
        with open(path, "rb") as f:
            f.seek(INDEX.offset_before(d, after))
            for line in f:
                if not line.endswith(b"\n"):
                    break  # being written right now
                try:
                    e = json.loads(line)
                except ValueError:
                    continue
                if e.get("seq", 0) > after:
                    out.append(e)
                    if len(out) >= limit:
                        break
    except OSError:
        pass
    return out


def read_partial(d):
    try:
        return json.loads((d / "partial.json").read_text())
    except (OSError, ValueError):
        return None


def _stamp(d):
    out = []
    for name in ("events.jsonl", "partial.json"):
        try:
            st = (d / name).stat()
            out.append((st.st_size, st.st_mtime_ns))
        except OSError:
            out.append(None)
    return out


def events(chat_id, after, wait, partial_seen=None):
    """Events after `after`; with nothing new, waits up to `wait` s for an event or a change of the partial reply.
    `partial_seen` is (n, length) of the partial reply the caller already has, or None for none."""
    d = chat_dir(chat_id)
    wait = max(0, min(MAX_WAIT, wait))
    deadline = time.time() + wait
    stamp = _stamp(d)
    watch_if_outdated(d, runner_info(d))  # an update left this chat on older code: it moves once it's idle
    while True:
        evs = read_events(d, after)
        partial = read_partial(d)
        now_seen = (partial.get("n"), len(partial.get("text") or "")) if partial else None
        if evs or now_seen != partial_seen or time.time() >= deadline:
            break
        while time.time() < deadline and _stamp(d) == stamp:
            time.sleep(0.1)
        stamp = _stamp(d)
    last = evs[-1]["seq"] if evs else after
    meta = read_meta(d)
    return {"events": evs, "last": last, "more": len(evs) >= EVENTS_PAGE, "partial": partial,
            "chat": chat_summary(d, meta)}


# ---------------------------------------------------------------------- files

def _dir_bytes(p):
    total = 0
    for root, _, files in os.walk(p):
        for f in files:
            try:
                total += os.lstat(os.path.join(root, f)).st_size
            except OSError:
                pass
    return total


def safe_name(name):
    keep = "".join(c if c.isalnum() or c in "._- " else "_" for c in name).strip(" .")
    return (keep or "file")[:120]


def file_info(d, fid):
    if not isinstance(fid, str) or not FILE_ID.fullmatch(fid):
        return None
    fd = d / "files" / fid
    try:
        names = [p for p in fd.iterdir() if p.is_file() and not p.is_symlink()]
    except OSError:
        return None
    if len(names) != 1:
        return None
    p = names[0]
    return {"fileId": fid, "name": p.name, "size": p.stat().st_size,
            "mime": mimetypes.guess_type(p.name)[0] or "application/octet-stream"}


def file_path(chat_id, fid):
    d = chat_dir(chat_id)
    f = file_info(d, fid)
    if not f:
        raise ChatError(404, "unknown_file", "unknown file")
    return d / "files" / fid / f["name"], f


def cleanup_uploads(d):
    up = d / "uploads"
    try:
        for p in up.iterdir():
            if time.time() - p.stat().st_mtime > STALE_UPLOAD:
                p.unlink(missing_ok=True)
    except OSError:
        pass


def upload_chunk(chat_id, upload_id, name, offset, total, data):
    """Appends one chunk. The phone picks upload_id (32 hex) and sends chunks in order; a chunk at the wrong
    offset gets 409 with `received`, so a retry after a lost answer resumes instead of duplicating bytes."""
    d = chat_dir(chat_id)
    if not isinstance(upload_id, str) or not FILE_ID.fullmatch(upload_id):
        raise ChatError(400, "bad_request", "upload: 32 lowercase hex characters")
    if not isinstance(name, str) or not name.strip() or len(name) > 255:
        raise ChatError(400, "bad_request", "name is required")
    if not (isinstance(total, int) and 0 < total <= MAX_UPLOAD):
        raise ChatError(413, "too_large", f"files can be at most {MAX_UPLOAD // (1024 * 1024)} MB")
    if not (isinstance(offset, int) and 0 <= offset < total) or len(data) == 0 or offset + len(data) > total:
        raise ChatError(400, "bad_request", "offset/total don't fit this chunk")
    done = file_info(d, upload_id)
    if done:
        return {"received": done["size"], "done": True, "file": done}
    up = d / "uploads"
    up.mkdir(exist_ok=True)
    part = up / f"{upload_id}.part"
    have = part.stat().st_size if part.exists() else 0
    if offset != have:
        raise _wrong_offset(have)
    if offset == 0:
        cleanup_uploads(d)
        if _dir_bytes(d) + total > MAX_CHAT_BYTES:
            raise ChatError(507, "disk_full", "This chat holds too many files; delete it or start a new chat.")
        if _dir_bytes(CHATS) + total > MAX_ALL_CHATS_BYTES:
            raise ChatError(507, "disk_full", "Chats on this PC hold too many files; delete some chats.")
        if shutil.disk_usage(d).free - total < MIN_FREE_BYTES:
            raise ChatError(507, "disk_full", "The PC's disk is almost full.")
    with open(part, "ab") as f:
        f.write(data)
    have += len(data)
    if have < total:
        return {"received": have, "done": False}
    fd = d / "files" / upload_id
    fd.mkdir(parents=True, exist_ok=True)
    os.replace(part, fd / safe_name(name))
    return {"received": have, "done": True, "file": file_info(d, upload_id)}


def _wrong_offset(have):
    e = ChatError(409, "wrong_offset", f"expected offset {have}")
    e.received = have
    return e
