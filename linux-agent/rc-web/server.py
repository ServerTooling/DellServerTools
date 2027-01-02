#!/usr/bin/env python3
"""Benchyard Agent: the JSON API (no web page) the Benchyard app uses to run Remote Control (Claude Code
Remote Control) for the folders in ~/repos. The contract is ../API.md.

Security model (all of these, in this order)
  * Listens on 127.0.0.1 only. It's reached through `tailscale serve`, which
    proxies tailnet requests to it and adds the caller's Tailscale identity.
  * Only requests whose Tailscale-User-Login matches this machine's Tailscale
    owner are allowed (anyone else on the tailnet, or anything without that
    header, gets 403).
  * /api/v1 requests must be signed by a paired device (devices.py): HMAC-SHA256 with the
    secret the app handed over when it paired with a one-time `benchyard-agent pair` code.
  * POSTs need a custom header (X-Requested-With: claude-rc-web).
  * Actions only take a folder name from the list (no paths, no commands), a key from a
    short allowlist, or a validated GitHub owner/repo. Permission modes are never offered.

Env (optional):
  RC_WEB_PORT=8787            port on 127.0.0.1
  RC_WEB_ROOTS=~/repos        colon-separated folders whose subfolders are listed
  RC_ASSISTANT_DIR=~/assistant  the Home assistant's folder
  RC_WEB_ALLOW=login@x,...    allowed Tailscale logins (default: this machine's owner)
"""
import json
import os
import re
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import agent_update  # noqa: E402  (next to this file; -I keeps the script dir off sys.path)
import assistant  # noqa: E402
import chat  # noqa: E402
import chat_runner  # noqa: E402
import claude_env  # noqa: E402
import devices  # noqa: E402
import folder_prefs  # noqa: E402
import logship  # noqa: E402
import memory  # noqa: E402
import runs  # noqa: E402
import search  # noqa: E402
import session_watch  # noqa: E402
import stats  # noqa: E402
import usage  # noqa: E402

API_VERSION = 1
CLAUDE_RC = Path(os.environ.get("CLAUDE_RC_SCRIPT") or (HERE.parent / "claude-rc.sh")).resolve()
PORT = int(os.environ.get("RC_WEB_PORT", "8787"))
ROOTS = [Path(os.path.expanduser(r)).resolve()
         for r in os.environ.get("RC_WEB_ROOTS", "~/repos").split(":") if r]
STATE_DIR = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "claude-rc"
ENV = {**os.environ, "PATH": f"{Path.home()}/.local/bin:/usr/local/bin:/usr/bin:/bin",
       "TERM": "xterm-256color", "LANG": os.environ.get("LANG", "C.UTF-8")}
for k in list(ENV):  # don't leak a parent Claude session's settings into child sessions
    if k.startswith(("CLAUDE", "ANTHROPIC")) and k not in ("CLAUDE_BIN", "CLAUDE_CONTROL_MEMORY"):
        ENV.pop(k)

KEYS = {"y": "y\r", "n": "n\r", "enter": "\r", "1": "1\r", "2": "2\r"}
# A menu line of Claude's terminal questions ("❯ 1. Yes, I trust this folder"), and labels that mean no.
MENU_LINE = re.compile(r"^\s*(?P<mark>[❯›>]\s*)?(?P<n>[0-9])[.)]\s+(?P<label>\S.*?)\s*$", re.M)
NO_LABEL = re.compile(r"^(no\b|don.?t\b|cancel\b|quit\b|exit\b)|\bexit\b", re.I)
# How long an answer may take to show its effect (the next question, or Remote Control connecting).
ANSWER_SETTLE_S = float(os.environ.get("RC_WEB_ANSWER_SETTLE", "12"))
ANSWER_POLL_S = 1.0
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")
LINK = re.compile(r"https://claude\.ai/code[^\s\"'<>\x00-\x1f\x7f]*")
LOG_TAIL = 256 * 1024
HEALTH = {0: "ok", 2: "waiting", 3: "down"}


def tailnet_owner():
    try:
        d = json.loads(subprocess.run(["tailscale", "status", "--json"], capture_output=True,
                                      text=True, timeout=10).stdout)
        return d["User"][str(d["Self"]["UserID"])]["LoginName"]
    except Exception:
        return None


def allowed_logins():
    allowed = {a.strip().lower() for a in os.environ.get("RC_WEB_ALLOW", "").split(",") if a.strip()}
    if not allowed:
        owner = tailnet_owner()
        if not owner:
            sys.exit("Benchyard Agent: can't read this machine's Tailscale owner; set RC_WEB_ALLOW.")
        allowed = {owner.lower()}
    return allowed


def linked_worktree(path):
    """True if `path` is a linked git worktree (`git worktree add`): its `.git` is a file pointing into
    another repository's `.git/worktrees/` (or a bare `repo.git/worktrees/`). Submodules (`.git/modules/`) and
    normal repositories are not. Reads one line, no git subprocess: this runs for every folder on every list."""
    try:
        with open(Path(path) / ".git", encoding="utf-8", errors="replace") as f:
            line = f.readline(4096)
    except OSError:  # no .git, or a .git directory (a normal repository)
        return False
    if not line.startswith("gitdir:"):
        return False
    gitdir = Path(path) / line[len("gitdir:"):].strip()  # an absolute gitdir replaces the folder part
    return gitdir.parent.name == "worktrees" and gitdir.parent.parent.name != "modules"


def folders():
    """{name: path} of the project folders: every non-hidden subfolder of each root, except linked worktrees
    (the repository they belong to lists them, with sizes, in GET stats) unless marked to start at boot, so
    the app still shows one it would otherwise start out of sight."""
    out = {}
    for root in ROOTS:
        if root.is_dir():
            for p in sorted(root.iterdir()):
                if p.is_dir() and not p.name.startswith(".") and (not linked_worktree(p) or autostart_on(p)):
                    out[p.name] = p
    return out


def rc(*args, timeout=90, env=None):
    r = subprocess.run([str(CLAUDE_RC), *args], capture_output=True, text=True,
                       timeout=timeout, env={**ENV, **(env or {})})
    return r.returncode, ANSI.sub("", r.stdout + r.stderr).strip()


def session_name(path):
    return "claude-rc-" + re.sub(r"[^A-Za-z0-9._\n-]", "_", path.name)


def screen_text(path):
    """What's on the session's screen right now ('' if not running)."""
    name = session_name(path)
    snap = STATE_DIR / f"{name}.web-screen"
    snap.unlink(missing_ok=True)
    try:
        r = subprocess.run(["screen", "-S", name, "-X", "hardcopy", str(snap)],
                           capture_output=True, env=ENV)
    except OSError:  # no GNU screen (claude-rc.sh needs it, so nothing runs there anyway)
        return ""
    if r.returncode != 0:
        return ""
    for _ in range(10):
        if snap.exists() and snap.stat().st_size:
            break
        subprocess.run(["sleep", "0.1"])
    try:
        return snap.read_text(errors="replace").rstrip()
    except OSError:
        return ""


AUTOSTART_FILE = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "claude-rc" / "autostart"


def autostart_on(path):
    try:
        return str(Path(path).resolve()) in AUTOSTART_FILE.read_text().split("\n")
    except OSError:
        return False


SCREEN_COLS = 80  # GNU screen's default width; a line this long continues on the next one


def unwrap(text):
    """Undo screen's hard wrapping: join a line to the next only when it filled the full width.
    (Joining every line glued the following text, e.g. "Or ask Claude…", onto wrapped links.)"""
    out, cur = [], ""
    for line in text.split("\n"):
        cur += line
        if len(line) < SCREEN_COLS:
            out.append(cur)
            cur = ""
    if cur:
        out.append(cur)
    return "\n".join(out)


def log_link(path):
    """The session's link from its screen log, or None. Claude prints it as a terminal hyperlink
    (OSC 8), so the screen shows only the folder name and the URL lives only in the raw log.
    Prefers the session's own link over the generic claude.ai/code one."""
    try:
        with open(STATE_DIR / f"{session_name(path)}.log", "rb") as f:
            f.seek(0, os.SEEK_END)
            f.seek(max(0, f.tell() - LOG_TAIL))
            text = f.read().decode("utf-8", "replace")
    except OSError:
        return None
    links = LINK.findall(text)
    sessions = [link for link in links if "/code/session_" in link]
    return (sessions or links or [None])[-1]


def last_used(path):
    """When Claude last wrote to one of the folder's conversations (epoch seconds), or None: what "recent use" means."""
    try:
        times = [f.stat().st_mtime for f in chat.project_dir(path).glob("*.jsonl") if f.is_file()]
    except OSError:
        return None
    return int(max(times)) if times else None


def status(name, path):
    rc_sid = chat.rc_resume_session(path)
    if rc_sid and chat.sweep_cloud_ended(path, [rc_sid]):
        # The Claude app ended or archived the conversation Remote Control was moved to: it is of no use here now.
        rc("stop", str(path))
    if chat.in_app(path):
        code = 3
    else:
        code, _ = rc("check", str(path), timeout=30)
    health = HEALTH.get(code, "down")
    short = str(path).replace(str(Path.home()), "~", 1)
    detail = {"ok": f"Connected · {short}",
              "waiting": f"Waiting for an answer · {short}"}.get(health, f"Not running · {short}")
    screen = screen_text(path) if health != "down" else ""
    links = LINK.findall(unwrap(screen))
    link = links[-1] if links else (log_link(path) if health != "down" else None)
    if chat.in_app(path):
        return {"name": name, "path": str(path), "health": "down", "detail": f"In-app · {short}",
                "autostart": autostart_on(path), "link": None, "screen": "", "mode": "app",
                "trusted": chat.trusted(path), "lastUsed": last_used(path)}
    return {"name": name, "path": str(path), "health": health, "detail": detail,
            "autostart": autostart_on(path), "link": link, "screen": screen[-1500:], "mode": "rc",
            "trusted": chat.trusted(path), "lastUsed": last_used(path)}


def claude_defaults():
    """Model and effort new Claude sessions get from ~/.claude/settings.json."""
    try:
        d = json.loads((Path.home() / ".claude" / "settings.json").read_text())
    except (OSError, ValueError):
        d = {}
    return {"model": d.get("model") or "Claude's default", "effort": d.get("effortLevel") or "default"}


def agent_info(user=None):
    return {"agentVersion": agent_update.installed_version(), "apiVersion": API_VERSION,
            "hostname": socket.gethostname(), "defaults": claude_defaults(), "user": user,
            "features": ["chat", "permission_mode", "sessions", "move_to_remote_control", "rename_session",
                         "reactions", "auto_compact", "memory", "session_state", "assistant", "quick_question", "runs",
                         "search", "folder_prefs", "logs", "trust"],
            "capabilities": chat_runner.capabilities(),
            # An API key in the agent's environment: Claude children never see it (claude_env.py), but the app warns.
            "apiKeyPresent": claude_env.api_key_present()}


DISK_SIZES = stats.DiskSizes()
USAGE = usage.UsageScanner()
LOGS = logship.Shipper()


def host_stats():
    """Host health and each running session's resource use (API.md, GET /api/v1/stats)."""
    disk = next((r for r in ROOTS if r.is_dir()), Path.home())
    fs = folders()
    out = stats.collect({name: session_name(path) for name, path in fs.items()}, disk_path=disk)
    out["host"]["diskPath"] = str(disk).replace(str(Path.home()), "~", 1)
    sizes = DISK_SIZES.get(fs)
    out["folders"] = [{"name": name, **sizes[name]} for name in fs if name in sizes]
    return out


def list_folders():
    fs = folders()
    with ThreadPoolExecutor(max_workers=8) as ex:
        return list(ex.map(lambda kv: status(*kv), fs.items()))


def run_action(req):
    """POST action: start | stop | restart | autostart | log | key, on a listed folder."""
    fs = folders()
    name, action = req.get("folder"), req.get("action")
    if not isinstance(name, str) or name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    path = fs[name]
    if action in ("start", "restart"):
        # Starting Remote Control by hand ends the old either/or "in-app mode" (1.4.0+: both run side by side).
        chat.set_in_app(path, False)
    if action == "start":
        code, out = rc("start", str(path))
    elif action == "stop":
        code, out = rc("stop", str(path))
    elif action == "restart":
        rc("stop", str(path))
        code, out = rc("start", str(path))
    elif action == "autostart":
        on = req.get("on")
        if not isinstance(on, bool):
            return 400, {"error": "on must be true or false", "code": "bad_request"}
        code, out = rc("autostart", "on" if on else "off", str(path), timeout=15)
    elif action == "log":
        code, out = rc("log", str(path))
    elif action == "key":
        key = KEYS.get(req.get("key")) if isinstance(req.get("key"), str) else None
        if not key:
            return 400, {"error": "key not allowed", "code": "key_not_allowed"}
        code, out = answer(path, req["key"], key)
    else:
        return 400, {"error": "unknown action", "code": "unknown_action"}
    return 200, {"code": code, "output": out, "status": status(name, path)}


def _health_word(path):
    """claude-rc's own health word (ok, waiting, disconnected, stopped, down, foreign-ok, foreign-bad)."""
    _, out = rc("check", str(path), timeout=30)
    words = out.split()
    return words[0] if words else "down"


def declined(screen, name):
    """Did the answer [name] say no to the question on [screen]? Read from the question itself, since which number is
    yes differs between Claude's questions: n, a menu choice labelled No/Exit/Don't, or Enter on one, or on [y/N]."""
    if name == "n":
        return True
    if name == "y":
        return False
    menu = list(MENU_LINE.finditer(screen))
    if name in ("1", "2"):
        chosen = next((m for m in reversed(menu) if m["n"] == name), None)
    else:  # enter: the highlighted choice, or a y/n prompt's default
        chosen = next((m for m in reversed(menu) if m["mark"]), None)
        if chosen is None:
            last = next((line for line in reversed(screen.splitlines()) if line.strip()), "")
            return bool(re.search(r"\[y/N\]|\(y/N\)", last))
    return bool(chosen and NO_LABEL.search(chosen["label"]))


def answer(path, name, key):
    """Types an answer into the folder's terminal and waits until it has shown its effect, so the app's next look at
    the folder is the real one. Claude in a new folder asks two one-time questions before Remote Control runs (the
    folder trust menu, then "Enable Remote Control?"), and an answer can end that Claude process (Remote Control then
    "did not start"). Starting it again was left to the user, who had to press Start once per question: an answer that
    wasn't a no and left nothing running now starts Remote Control again at once."""
    before = screen_text(path)
    r = subprocess.run(["screen", "-S", session_name(path), "-X", "stuff", key],
                       capture_output=True, text=True, env=ENV)
    code, out = r.returncode, (r.stdout + r.stderr).strip() or f"sent {name}"
    if code != 0:
        return code, out
    deadline = time.monotonic() + ANSWER_SETTLE_S
    while time.monotonic() < deadline:
        time.sleep(ANSWER_POLL_S)
        word = _health_word(path)
        if word in ("ok", "foreign-ok", "foreign-bad", "stopped"):
            break
        if word == "waiting" and screen_text(path) != before:
            break  # the next question is up
        if word == "down":
            if not declined(before, name) and not chat.in_app(path):
                code, started = rc("start", str(path))
                return code, f"{out}\nClaude stopped after that answer; starting Remote Control again.\n{started}"
            break  # a no: Claude stopped as asked
    return 0, out


def trust_folder(req):
    """POST trust: the user's yes to Claude's folder trust question, asked in the app (API.md)."""
    fs = folders()
    name = req.get("folder")
    if not isinstance(name, str) or name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    path = fs[name]
    if not chat.trusted(path) and not chat.trust(path):
        return 500, {"error": "Couldn't save the answer in ~/.claude.json on the PC. Try again, or open Claude in "
                              "this folder on the PC once and accept its trust question.", "code": "trust_failed"}
    return 200, {"status": status(name, path)}


def create_folder(req):
    """Clone a GitHub repo, or make a new empty git folder, under the first root."""
    root = ROOTS[0]
    kind = req.get("kind")
    if kind == "clone":
        parsed = parse_github(req.get("repo"))
        if not parsed:
            return 400, {"error": "Use owner/repo, https://github.com/owner/repo or git@github.com:owner/repo",
                         "code": "bad_repo"}
        owner, repo = parsed
        name, url = repo, f"git@github.com:{owner}/{repo}.git"
    elif kind == "new":
        name = req.get("name").strip() if isinstance(req.get("name"), str) else ""
        if not FOLDER_RE.fullmatch(name) or name in (".", ".."):
            return 400, {"error": "Folder names: letters, numbers, - _ . (max 100), not starting with . or -",
                         "code": "bad_name"}
    else:
        return 400, {"error": "unknown kind", "code": "bad_request"}

    root.mkdir(parents=True, exist_ok=True)
    path = root / name
    if path.exists():
        return 409, {"error": f"{path.name} already exists in {root}", "code": "exists"}

    if kind == "clone":
        r = subprocess.run(["git", "clone", "--quiet", "--", url, str(path)],
                           capture_output=True, text=True, timeout=600, env=GIT_ENV)
    else:
        path.mkdir()
        r = subprocess.run(["git", "init", "--quiet", "-b", "main", str(path)],
                           capture_output=True, text=True, timeout=60, env=GIT_ENV)
    out = (r.stdout + r.stderr).strip()
    if r.returncode != 0:
        if kind == "new" and path.exists() and not any(p for p in path.iterdir() if p.name != ".git"):
            subprocess.run(["rm", "-rf", "--", str(path)])
        return 400, {"error": out or "failed", "code": "failed"}
    try:
        folder_prefs.note_created(name)
    except Exception:  # the folder exists: a preferences file that can't be written must not turn that into an error
        pass
    msg = f"Cloned {url} into {path}" if kind == "clone" else f"Created {path} (git init, branch main)"
    return 200, {"output": msg, "status": status(name, path)}


UPDATE_LOCK = threading.Lock()


def check_update():
    try:
        return 200, agent_update.check()
    except agent_update.UpdateError as e:
        return 502, {"error": str(e), "code": "update_failed"}


def run_update():
    if not UPDATE_LOCK.acquire(blocking=False):
        return 409, {"error": "an update is already running", "code": "busy"}
    try:
        r = agent_update.update(detached=True)
    except agent_update.UpdateError as e:
        return 502, {"error": str(e), "code": "update_failed"}
    finally:
        UPDATE_LOCK.release()
    msg = (f"Updated {r['from']} -> {r['to']}; the agent restarts in a few seconds." if r["updated"]
           else f"{r['from']} is the newest version.")
    return 200, {**r, "output": msg, "restarting": r["updated"]}


# ---------------------------------------------------------------------- in-app chats (chat.py)

def set_mode(req):
    """POST mode: a folder runs Remote Control ("rc") or in-app chats ("app"), never both. Switching keeps the
    conversation: in-app chats continue the newest conversation, and Remote Control continues it back."""
    fs = folders()
    name, mode = req.get("folder"), req.get("mode")
    if not isinstance(name, str) or name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    path = fs[name]
    if mode == "app":
        if not chat.trusted(path):
            return 409, {"error": "Claude hasn't been trusted in this folder yet. Open Claude there once on the PC "
                                  "(or start Remote Control and accept the trust question), then switch.",
                         "code": "not_trusted"}
        code, out = rc("stop", str(path))
        chat.set_in_app(path, True)
        return 200, {"code": 0, "output": "In-app mode: Remote Control is off; chat from this app.",
                     "status": status(name, path)}
    if mode == "rc":
        chat.stop_folder_runners(name)
        chat.set_in_app(path, False)
        code, out = rc("start", str(path))
        return 200, {"code": code, "output": out, "status": status(name, path)}
    return 400, {"error": "mode must be rc or app", "code": "bad_request"}


def _rc_running(path):
    return rc("check", str(path), timeout=30)[0] in (0, 2)


RC_HAS_IT = {"error": "Remote Control is using this conversation. Move it into the app (that stops Remote Control), "
                      "or open another one.", "code": "remote_control_session"}


def chat_folders():
    """The folders in-app chats can be in: the listed ones, the Home assistant's and quick questions'. Only chats
    and their sessions list take the last two; Remote Control, keys and autostart don't."""
    return {**folders(), **assistant.chat_folders()}


def assistant_state():
    """GET assistant: is the Home folder usable, and how its MCP connections did. Names, states and fixed sentences
    only: nothing else from connections.json leaves the PC."""
    error = assistant.setup(chat.trusted)
    homes = [d for d, m in chat.all_chats() if m.get("folder") == assistant.HOME_FOLDER]
    return 200, {"folder": assistant.HOME_FOLDER, "quickFolder": assistant.QUICK_FOLDER, "error": error,
                 **assistant.connections(homes, chat_runner.clean_env())}


def chat_start(req):
    """POST chat/start: one of the folder's chats (sessions), its runner started; they run next to Remote Control.
    "chat" opens that chat, "session" a conversation of the folder (its chat, or a new chat resuming it), "new": true
    starts a new conversation, and none of them the chat used last. "takeOver": true first stops Remote Control and
    continues its conversation here (or "session"), like the older move to in-app mode."""
    fs = chat_folders()
    name, new, cid = req.get("folder"), req.get("new", False), req.get("chat")
    session, take = req.get("session"), req.get("takeOver", False)
    if not isinstance(name, str) or name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    if not isinstance(new, bool) or not isinstance(take, bool):
        return 400, {"error": "new and takeOver must be true or false", "code": "bad_request"}
    if sum(x is not None for x in (cid, session)) + new + (take and cid is not None) > 1:
        return 400, {"error": "pick one of chat, session, new, takeOver", "code": "bad_request"}
    if cid is not None and not isinstance(cid, str):
        return 400, {"error": "chat must be a chat id", "code": "bad_request"}
    path = fs[name]
    if name == assistant.HOME_FOLDER:
        error = assistant.setup(chat.trusted, opening=True)
        if error:
            return 409, {"error": error, "code": "assistant_unavailable"}
    elif name == assistant.QUICK_FOLDER:
        if take or session is not None:
            return 400, {"error": "a quick question takes only new or chat", "code": "bad_request"}
        new = cid is None  # every question gets its own conversation
        if new and not assistant.tidy_quick(chat):
            return 429, {"error": "Claude is still answering your last quick questions; try again in a moment.",
                         "code": "too_many_chats"}
    elif not chat.trusted(path):
        return 409, {"error": "Claude hasn't been trusted in this folder yet. Trust it from the app, or open "
                              "Claude there once on the PC and accept its trust question.", "code": "not_trusted"}
    if take:
        rc("stop", str(path))
        session = session or chat.latest_conversation(path)
        if session is None:
            new = True
    held = chat.folder_chats_by_session(name)
    busy_rc = None if take else (lambda: _rc_running(path))  # asked only when it matters (it runs `rc check`)
    rc_sid = chat.rc_resume_session(path)
    if cid is not None:
        d = chat.folder_chat_dir(name, cid)
        if d is None:
            return 404, {"error": "This session no longer exists on the PC.", "code": "unknown_chat"}
        meta = chat.read_meta(d)
        if busy_rc and meta.get("sessionId") == rc_sid and busy_rc():
            return 409, RC_HAS_IT
    elif session is not None:
        if busy_rc and session == rc_sid and busy_rc():
            return 409, RC_HAS_IT
        if session in held:
            meta = held[session][1]
        elif not chat.conversation_exists(path, session):
            return 404, {"error": "This conversation no longer exists on the PC.", "code": "unknown_session"}
        elif busy_rc and session == chat.latest_conversation(path) and busy_rc():
            return 409, RC_HAS_IT
        else:
            meta = chat.create_chat(name, path, session=session)
    else:
        # The chat used last, leaving out archived ones and ones moved to Remote Control.
        hidden = chat.archived_sessions()
        existing = [d for d, m in chat.all_chats() if m.get("folder") == name and m.get("sessionId") not in hidden
                    and not chat.released(d)]
        if existing and not new:
            meta = chat.read_meta(max(existing, key=chat.last_used))
        else:
            # The first chat continues the folder's newest conversation (e.g. the Remote Control one) unless Remote
            # Control is running there (two Claudes never write one conversation); "new" starts a fresh one.
            cont = not new and not existing and not _rc_running(path)
            meta = chat.create_chat(name, path, continue_last=cont)
    d = chat.chat_dir(meta["id"])
    chat.set_released(d, False)  # back in the app (Remote Control was stopped, or isn't on this conversation)
    if meta.get("sessionId") in chat.archived_sessions():
        chat.set_archived(meta["sessionId"], False)  # opening an archived conversation brings it back
    if name == assistant.HOME_FOLDER:
        assistant.sleep_others(chat, d)
    chat.ensure_runner(d, ENV)
    chat.mark_opened(d)
    return 200, {"chat": chat.chat_summary(d, chat.read_meta(d))}


def sessions_list(q):
    fs = chat_folders()
    name = (q.get("folder") or [None])[0]
    if name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    archived = (q.get("archived") or ["0"])[0] == "1"
    chat.sweep_cloud_ended(fs[name], chat.conversation_ids(fs[name]))
    rc_sid = chat.rc_resume_session(fs[name])
    if rc_sid and not _rc_running(fs[name]):
        rc_sid = None
    return 200, {"sessions": chat.list_sessions(name, fs[name], archived, rc_sid)}


def search_all(q):
    """GET search: transcripts of the listed folders and the memory notes (search.py). Only a listed folder's own
    transcript directory is read."""
    try:
        projects = {name: chat.project_dir(path) for name, path in folders().items()}
        return 200, search.run((q.get("q") or [None])[0], projects, chat.conversation_title)
    except search.SearchError as e:
        return e.status, {"error": str(e), "code": e.code}


def sessions_state():
    """GET sessions/state: which live Claude Code sessions on this PC need you (session_watch.py). Paths stay
    here: each entry names the listed folder its working directory is in (or is), else null."""
    fs = folders()
    out, builds = RUNS.alerts()
    for s in session_watch.watch():
        if s["sessionId"] in builds:
            continue  # a build's own Claude: its entry says what the build needs
        cwd = Path(s.pop("cwd"))
        s["folder"] = next((n for n, p in fs.items() if cwd == p or p in cwd.parents), None)
        s["name"] = s["name"] or s["folder"] or assistant.display_name(cwd) or cwd.name
        out.append(s)
    out.sort(key=lambda s: (s["state"] != "needs_you", s["waitingSince"] or 0))
    return 200, {"sessions": out}


def runs_get(path, q):
    """GET specs and runs (runs.py)."""
    if path == "/api/v1/specs":
        if "folder" in q or "spec" in q:
            return 200, {"spec": RUNS.spec(folders(), (q.get("folder") or [None])[0], (q.get("spec") or [None])[0])}
        return 200, {"specs": RUNS.specs(folders())}
    if path == "/api/v1/runs":
        return 200, RUNS.list()
    after = _int(q, "after", 0)
    if after is None:
        return 400, {"error": "after is a number", "code": "bad_request"}
    return 200, RUNS.detail(path[len("/api/v1/runs/"):], after)


def runs_post(path, req):
    """POST specs/approve, runs and runs/<id>/<action>: only ever from a paired device's signed request."""
    if path == "/api/v1/specs/approve":
        return 200, {"spec": RUNS.approve(folders(), req)}
    if path == "/api/v1/specs/settings":
        return 200, {"settings": RUNS.settings(folders(), req)}
    if path == "/api/v1/runs":
        return 201, RUNS.start(folders(), req)
    run_id, _, action = path[len("/api/v1/runs/"):].partition("/")
    if action == "stop":
        return 200, RUNS.stop(run_id)
    if action == "dismiss":
        return 200, RUNS.dismiss(run_id)
    if action == "push":
        return 200, RUNS.push(run_id)
    if action == "permission":
        return 200, RUNS.answer(run_id, req)
    if action == "permission_mode":
        return 200, RUNS.set_mode(run_id, req)
    return 404, {"error": "not found", "code": "not_found"}


def _is_runs(path):
    return path in ("/api/v1/specs", "/api/v1/specs/approve", "/api/v1/specs/settings", "/api/v1/runs") or \
        path.startswith("/api/v1/runs/")


def session_to_remote_control(req):
    """POST sessions/remote_control (1.5.0+): Remote Control continues this conversation. Its in-app chat (if any) is
    put to sleep and let go of it, and Remote Control already running in the folder is restarted on it."""
    fs = folders()
    name, session = req.get("folder"), req.get("session")
    if not isinstance(name, str) or name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    path = fs[name]
    held = chat.folder_chats_by_session(name)
    if not isinstance(session, str) or not (session in held or chat.conversation_exists(path, session)):
        return 404, {"error": "This conversation no longer exists on the PC.", "code": "unknown_session"}
    if not chat.conversation_exists(path, session):
        return 409, {"error": "Nothing to continue yet: send a message in this session first.", "code": "empty_session"}
    if session in held:
        d = held[session][0]
        if chat.runner_state(d)["busy"]:
            return 409, {"error": "Claude is working in this session; move it once it's done.", "code": "busy"}
        chat.stop_runner(d)
        chat.set_released(d, True)
    chat.set_in_app(path, False)
    chat.set_archived(session, False)
    rc("stop", str(path))
    # The session id is checked above (a conversation file of this folder); claude-rc.sh checks its shape again.
    code, out = rc("start", str(path), env={"CLAUDE_RC_RESUME": session})
    return 200, {"code": code, "output": out, "status": status(name, path)}


def session_rename(req):
    """POST sessions/rename (1.6.0+): gives a conversation a name, the one `claude --resume`, Remote Control and the
    app show. Works while Claude is working: the name is appended to its transcript as Claude's own /rename does."""
    fs = chat_folders()
    name, session = req.get("folder"), req.get("session")
    if not isinstance(name, str) or name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    title = chat.clean_title(req.get("title"))
    if title is None:
        return 400, {"error": f"Give a name of 1 to {chat.MAX_TITLE} characters on one line.", "code": "bad_title"}
    held = chat.folder_chats_by_session(name)
    if not isinstance(session, str) or not (session in held or chat.conversation_exists(fs[name], session)):
        return 404, {"error": "This conversation no longer exists on the PC.", "code": "unknown_session"}
    chat.rename_session(fs[name], session, title, held[session][0] if session in held else None)
    return 200, {"ok": True, "title": title}


RC_ARCHIVE = {"error": "Remote Control is running this conversation. Archiving it stops Remote Control in this "
                         "folder.", "code": "remote_control_session"}


def remote_control_holds(name, path, session, held, open_in):
    """Is the folder's Remote Control running this conversation? `open_in`: session_watch.holders() for it. Live
    processes that name it in their roster decide; without any, the conversation Remote Control was moved to, else
    (server mode continues the newest) the newest conversation, as chat/start assumes."""
    if name not in folders():
        return False  # the assistant's and quick questions' folders have no Remote Control
    if session in held and not chat.released(held[session][0]):
        return False  # an in-app chat has it: Remote Control started a new conversation next to it
    if open_in:
        guess = "remote_control" in open_in
    else:
        rc_sid = chat.rc_resume_session(path)
        guess = session == rc_sid or (rc_sid is None and session == chat.latest_conversation(path))
    return guess and _rc_running(path)


def session_archive(req):
    """POST sessions/archive: hides a conversation from the sessions list (or brings it back) and stops what runs it
    here. Nothing is deleted. An idle chat on it is put to sleep; Remote Control running it is stopped only with
    "stopRemoteControl": true (it ends Remote Control for the whole folder), else 409 so the app can ask. A terminal
    that has it open is left alone and reported."""
    fs = chat_folders()
    name, session, on = req.get("folder"), req.get("session"), req.get("archived", True)
    stop_rc = req.get("stopRemoteControl", False)
    if not isinstance(name, str) or name not in fs:
        return 400, {"error": "unknown folder", "code": "unknown_folder"}
    if not isinstance(on, bool) or not isinstance(stop_rc, bool):
        return 400, {"error": "archived and stopRemoteControl must be true or false", "code": "bad_request"}
    path = fs[name]
    held = chat.folder_chats_by_session(name)
    if not isinstance(session, str) or not (session in held or chat.conversation_exists(path, session)):
        return 404, {"error": "This conversation no longer exists on the PC.", "code": "unknown_session"}
    out = {"ok": True, "archived": on}
    if on:
        if session in held and chat.runner_state(held[session][0])["busy"]:
            return 409, {"error": "Claude is working in this session; archive it once it's done.", "code": "busy"}
        open_in = session_watch.holders(session)
        rc_has_it = remote_control_holds(name, path, session, held, open_in)
        if rc_has_it and not stop_rc:
            return 409, RC_ARCHIVE
        if session in held:
            chat.stop_runner(held[session][0])
        if rc_has_it:
            rc("stop", str(path))
            chat.forget_rc_resume(path, session)  # a restart must not continue (and unarchive) it
            out["stoppedRemoteControl"] = True
        elif "terminal" in open_in:
            out["openInTerminal"] = True
    chat.set_archived(session, on)
    return 200, out


def chat_post(path, req):
    sub = path[len("/api/v1/chat/"):]
    if sub == "start":
        return chat_start(req)
    cid = req.get("chat")
    if chat.folder_chat_dir(chat.RUNS_FOLDER, cid):  # a build: runs/<id>/… is the only way in
        return 404, {"error": "unknown chat", "code": "unknown_chat"}
    if sub == "send":
        return 200, chat.send(cid, req, ENV)
    if sub == "interrupt":
        return 200, chat.interrupt(cid)
    if sub == "permission":
        return 200, chat.answer_permission(cid, req)
    if sub == "react":
        return 200, chat.react(cid, req, ENV)
    if sub == "permission_mode":
        return 200, chat.set_permission_mode(cid, req, ENV)
    if sub == "stop":
        return 200, chat.stop(cid)
    if sub == "delete":
        chat.delete_chat(cid)
        return 200, {"ok": True}
    return 404, {"error": "not found", "code": "not_found"}


def _int(q, key, default=None):
    v = (q.get(key) or [None])[0]
    if v is None:
        return default
    return int(v) if re.fullmatch(r"-?\d{1,15}", v) else None


def parse_range(header, size):
    """'bytes=a-b' / 'bytes=a-' / 'bytes=-n' -> (start, end) inclusive, or None for the whole file.
    Raises ValueError for a range outside the file."""
    if not header:
        return None
    m = re.fullmatch(r"bytes=(\d*)-(\d*)", header.strip())
    if not m or (not m.group(1) and not m.group(2)):
        return None
    if m.group(1):
        start = int(m.group(1))
        end = min(int(m.group(2)), size - 1) if m.group(2) else size - 1
    else:
        start, end = max(0, size - int(m.group(2))), size - 1
    if start >= size or start > end:
        raise ValueError("range not satisfiable")
    return start, end


class PairLimiter:
    """At most `limit` pairing attempts a minute, whatever the code says."""

    def __init__(self, limit=5, window=60, clock=time.time):
        self.limit, self.window, self.clock = limit, window, clock
        self.hits = []
        self.lock = threading.Lock()

    def allow(self):
        with self.lock:
            now = self.clock()
            self.hits = [t for t in self.hits if now - t < self.window]
            if len(self.hits) >= self.limit:
                return False
            self.hits.append(now)
            return True


MAX_BODY = 4096
MEMORY_MAX_BODY = 4 * memory.BODY_MAX  # JSON escaping can inflate a body
# The first-time choice names every folder in use in one request (up to folder_prefs.MAX_NAMES long names), far over
# MAX_BODY; only that endpoint may be this big, and a signed owner request is the only way to reach it.
FOLDER_PREFS_MAX_BODY = 1024 * 1024
# chat/send: MAX_TEXT characters at the worst JSON escaping (12 bytes: a character outside the BMP as two \\uXXXX
# escapes) plus its other fields (id, voice, up to MAX_FILES_PER_MESSAGE file ids). Only that endpoint may be this
# big; the runner socket (chat_runner.MAX_REQUEST) must take what it forwards.
CHAT_SEND_MAX_BODY = 12 * chat.MAX_TEXT + 16 * 1024
# A refused body up to this size is read and dropped before the answer (see _discard).
DISCARD_MAX = chat.MAX_CHUNK
CHAT_SEND_PATH = "/api/v1/chat/send"

# X-App-Version: informational, so unsigned (API.md); anything else is ignored, never logged.
APP_VERSION = re.compile(r"^[0-9A-Za-z][0-9A-Za-z.+_-]{0,39}$")


class Agent(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, addr, allowed, store=None, codes=None):
        super().__init__(addr, Handler)
        self.allowed = {a.lower() for a in allowed}
        self.store = store or devices.DeviceStore()
        self.codes = codes or devices.PairingCodes()
        self.verifier = devices.Verifier(self.store)
        self.pair_limiter = PairLimiter()
        self.app_versions = {}  # paired device -> the app version it last sent


def redact_query(line):
    """A log line without what was searched for: queries are the user's own text and are never logged."""
    return re.sub(r"(/api/v1/search)\?\S*", r"\1?…", line)


class Handler(BaseHTTPRequestHandler):
    server_version = "claude-rc-agent"

    def log_message(self, fmt, *args):
        # The request line and the caller's login only: never headers (signatures) or bodies (secrets).
        sys.stderr.write("%s %s\n" % (self.headers.get("Tailscale-User-Login", "-"), redact_query(fmt % args)))

    def handle_one_request(self):
        # The phone drops long polls and downloads whenever it likes (network change, app paused): writing the
        # response then fails, which is no error of ours and needs no traceback in the log.
        try:
            super().handle_one_request()
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def _authorized(self):
        if self.client_address[0] not in ("127.0.0.1", "::1"):
            return False
        return (self.headers.get("Tailscale-User-Login") or "").lower() in self.server.allowed

    def _send(self, code, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype + "; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy",
                         "default-src 'none'; frame-ancestors 'none'")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _json(self, code, obj):
        self._send(code, json.dumps(obj))

    def _body(self, limit=MAX_BODY):
        """The raw body, or None when it's too big to be one of ours."""
        try:
            n = int(self.headers.get("Content-Length") or "0")
        except ValueError:
            return None
        if n < 0 or n > limit:
            self._discard(n)
            return None
        return self.rfile.read(n) if n else b""

    def _discard(self, n):
        """Reads and drops a refused body so the client gets our answer instead of a broken pipe
        (it is still sending when we reply), up to the size an upload may have anyway; past that
        the connection is just closed."""
        self.close_connection = True
        if not 0 < n <= DISCARD_MAX:
            return
        # A client that announced a body it never sends must not hold this thread: stop after 2 s of silence.
        self.connection.settimeout(2)
        try:
            while n > 0:
                chunk = self.rfile.read1(min(n, 64 * 1024))
                if not chunk:
                    break
                n -= len(chunk)
        except OSError:
            pass

    @staticmethod
    def _parse(body):
        try:
            req = json.loads(body or b"{}")
        except ValueError:
            return None
        return req if isinstance(req, dict) else None

    def _signed(self, method, body):
        """The paired device's name, or None after answering 401/429."""
        try:
            device = self.server.verifier.verify(method, self.path, self.headers, body)
        except devices.AuthError as e:
            self._json(e.status, {"error": str(e), "code": e.code})
            return None
        self._note_app_version(device)
        return device

    def _note_app_version(self, device):
        """Logs the app version a device sends when it changes (not on every poll); info lists the last ones."""
        version = self.headers.get("X-App-Version") or ""
        if APP_VERSION.match(version) and self.server.app_versions.get(device) != version:
            self.server.app_versions[device] = version
            sys.stderr.write("device %s: app %s\n" % (device, version))

    def do_GET(self):
        if not self._authorized():
            return self._json(403, {"error": "forbidden", "code": "forbidden"})
        if not self.path.startswith("/api/v1/"):
            return self._json(404, {"error": "not found", "code": "not_found"})
        if self._signed("GET", b"") is None:
            return
        user = self.headers.get("Tailscale-User-Name")
        url = urllib.parse.urlsplit(self.path)
        q = urllib.parse.parse_qs(url.query)
        try:
            if url.path == "/api/v1/sessions":
                return self._json(*sessions_list(q))
            if url.path == "/api/v1/search":
                return self._json(*search_all(q))
            if url.path == "/api/v1/sessions/state":
                return self._json(*sessions_state())
            if url.path == "/api/v1/assistant":
                return self._json(*assistant_state())
            if _is_runs(url.path):
                return self._json(*runs_get(url.path, q))
            if url.path == "/api/v1/chats":
                folder = (q.get("folder") or [None])[0]
                return self._json(200, {"chats": chat.list_chats(folder)})
            if url.path == "/api/v1/chat/events":
                after, wait = _int(q, "after", 0), _int(q, "wait", 0)
                pn, pl = _int(q, "pn"), _int(q, "pl")
                if after is None or wait is None:
                    return self._json(400, {"error": "after and wait are numbers", "code": "bad_request"})
                seen = (pn, pl) if pn is not None and pl is not None else None
                return self._json(200, chat.events((q.get("chat") or [None])[0], after, wait, seen))
            if url.path == "/api/v1/file":
                return self._file((q.get("chat") or [None])[0], (q.get("file") or [None])[0])
            if url.path == "/api/v1/memory":
                name = (q.get("name") or [None])[0]
                return self._json(200, memory.read(name) if name is not None else memory.list_memories())
        except chat.ChatError as e:
            return self._json(e.status, {"error": str(e), "code": e.code})
        except memory.MemoryFailure as e:
            return self._json(e.status, {"error": str(e), "code": e.code})
        if self.path == "/api/v1/info":
            return self._json(200, {**agent_info(user), "appVersions": dict(self.server.app_versions)})
        if self.path == "/api/v1/folders":
            return self._json(200, {"folders": list_folders(), "user": user, "defaults": claude_defaults()})
        if self.path == "/api/v1/update":
            return self._json(*check_update())
        if self.path == "/api/v1/stats":
            return self._json(200, host_stats())
        if url.path == "/api/v1/usage":
            return self._json(200, USAGE.snapshot())
        if url.path == "/api/v1/folder_prefs":
            return self._json(200, folder_prefs.get(folders()))
        if url.path == "/api/v1/logs":
            return self._json(200, LOGS.view())
        return self._json(404, {"error": "not found", "code": "not_found"})

    def do_POST(self):
        if not self._authorized():
            return self._json(403, {"error": "forbidden", "code": "forbidden"})
        if self.headers.get("X-Requested-With") != "claude-rc-web":
            return self._json(400, {"error": "missing header", "code": "missing_header"})
        upload = urllib.parse.urlsplit(self.path).path == "/api/v1/upload"
        prefs = urllib.parse.urlsplit(self.path).path == "/api/v1/folder_prefs"
        chat_send = urllib.parse.urlsplit(self.path).path == CHAT_SEND_PATH
        body = self._body(chat.MAX_CHUNK if upload else MEMORY_MAX_BODY if self._is_memory()
                          else FOLDER_PREFS_MAX_BODY if prefs else CHAT_SEND_MAX_BODY if chat_send else MAX_BODY)
        if body is None:
            return self._json(413, {"error": "request too large", "code": "too_large"})
        if self.path == "/api/v1/pair":
            return self._pair(body)
        if not self.path.startswith("/api/v1/"):
            return self._json(404, {"error": "not found", "code": "not_found"})
        if self._signed("POST", body) is None:
            return
        if upload:
            return self._upload(body)
        req = self._parse(body)
        if req is None:
            return self._json(400, {"error": "bad request", "code": "bad_request"})
        if self._is_memory():
            return self._memory_write(req, edit=False)
        if self.path == "/api/v1/action":
            return self._json(*run_action(req))
        if self.path == "/api/v1/create":
            return self._json(*create_folder(req))
        if self.path == "/api/v1/trust":
            return self._json(*trust_folder(req))
        if self.path == "/api/v1/update":
            return self._json(*run_update())
        if self.path == "/api/v1/folder_prefs":
            try:
                return self._json(200, folder_prefs.change(folders(), req))
            except folder_prefs.PrefsError as e:
                return self._json(e.status, {"error": str(e), "code": e.code})
            except OSError:  # the preferences folder can't be written: say so rather than dropping the connection
                return self._json(500, {"error": "preferences could not be saved", "code": "internal"})
        if self.path == "/api/v1/logs":
            try:
                return self._json(200, LOGS.configure(req))
            except logship.LogsError as e:
                return self._json(e.status, {"error": str(e), "code": e.code})
            except OSError:
                return self._json(500, {"error": "settings could not be saved", "code": "internal"})
        try:
            if self.path == "/api/v1/mode":
                return self._json(*set_mode(req))
            if self.path == "/api/v1/sessions/archive":
                return self._json(*session_archive(req))
            if self.path == "/api/v1/sessions/rename":
                return self._json(*session_rename(req))
            if self.path == "/api/v1/sessions/remote_control":
                return self._json(*session_to_remote_control(req))
            if _is_runs(self.path):
                return self._json(*runs_post(self.path, req))
            if self.path.startswith("/api/v1/chat/"):
                return self._json(*chat_post(self.path, req))
        except chat.ChatError as e:
            return self._json(e.status, {"error": str(e), "code": e.code, **_extra(e)})
        return self._json(404, {"error": "not found", "code": "not_found"})

    # Memory (API.md "Memory"): PUT edits and DELETE removes, both signed and CSRF-checked like POST.
    def _is_memory(self):
        return urllib.parse.urlsplit(self.path).path == "/api/v1/memory"

    def _memory_write(self, req, edit):
        try:
            args = (req.get("name"), req.get("description"), req.get("type"), req.get("body", ""))
            return self._json(200 if edit else 201, memory.edit(*args) if edit else memory.add(*args))
        except memory.MemoryFailure as e:
            return self._json(e.status, {"error": str(e), "code": e.code})

    def _memory_mutation(self, method):
        if not self._authorized():
            return self._json(403, {"error": "forbidden", "code": "forbidden"})
        if self.headers.get("X-Requested-With") != "claude-rc-web":
            return self._json(400, {"error": "missing header", "code": "missing_header"})
        if not self._is_memory():
            return self._json(404, {"error": "not found", "code": "not_found"})
        body = self._body(MEMORY_MAX_BODY)
        if body is None:
            return self._json(413, {"error": "request too large", "code": "too_large"})
        if self._signed(method, body) is None:
            return
        if method == "PUT":
            req = self._parse(body)
            if req is None:
                return self._json(400, {"error": "bad request", "code": "bad_request"})
            return self._memory_write(req, edit=True)
        name = (urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query).get("name") or [None])[0]
        try:
            return self._json(200, memory.delete(name))
        except memory.MemoryFailure as e:
            return self._json(e.status, {"error": str(e), "code": e.code})

    def do_PUT(self):
        self._memory_mutation("PUT")

    def do_DELETE(self):
        self._memory_mutation("DELETE")

    def _upload(self, body):
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
        try:
            r = chat.upload_chunk((q.get("chat") or [None])[0], (q.get("upload") or [None])[0],
                                  (q.get("name") or [None])[0], _int(q, "offset"), _int(q, "total"), body)
        except chat.ChatError as e:
            return self._json(e.status, {"error": str(e), "code": e.code, **_extra(e)})
        return self._json(200, r)

    def _file(self, chat_id, file_id):
        path, info = chat.file_path(chat_id, file_id)
        size = info["size"]
        try:
            rng = parse_range(self.headers.get("Range"), size)
        except ValueError:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        start, end = rng or (0, size - 1)
        length = max(0, end - start + 1) if size else 0
        self.send_response(206 if rng else 200)
        self.send_header("Content-Type", info["mime"])
        self.send_header("Content-Length", str(length))
        self.send_header("Accept-Ranges", "bytes")
        if rng:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Disposition",
                         "attachment; filename*=UTF-8''" + urllib.parse.quote(info["name"]))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        with open(path, "rb") as f:
            f.seek(start)
            left = length
            while left > 0:
                data = f.read(min(256 * 1024, left))
                if not data:
                    break
                self.wfile.write(data)
                left -= len(data)

    def _pair(self, body):
        if not self.server.pair_limiter.allow():
            return self._json(429, {"error": "too many pairing attempts; wait a minute", "code": "rate_limited"})
        req = self._parse(body)
        if req is None:
            return self._json(400, {"error": "bad request", "code": "bad_request"})
        name, secret_hex, code = req.get("deviceName"), req.get("secret"), req.get("code")
        if not devices.valid_name(name):
            return self._json(400, {"error": "deviceName: letters, numbers, space . _ - (max 64)", "code": "bad_name"})
        if not devices.valid_secret(secret_hex):
            return self._json(400, {"error": "secret must be 64 lowercase hex characters", "code": "bad_secret"})
        if not self.server.codes.redeem(code):
            return self._json(403, {"error": "Wrong or expired code. Run `benchyard-agent pair` on the PC for a new one.",
                                    "code": "bad_code"})
        self.server.store.add(name, secret_hex)
        self._note_app_version(name)
        return self._json(200, {"device": name, **agent_info(self.headers.get("Tailscale-User-Name"))})


def _extra(e):
    return {"received": e.received} if hasattr(e, "received") else {}


FOLDER_RE = re.compile(r"[A-Za-z0-9_][A-Za-z0-9._-]{0,99}")
GH_OWNER = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})"
GH_REPO = r"[A-Za-z0-9._-]{1,100}"
GH_PATTERNS = [
    re.compile(rf"({GH_OWNER})/({GH_REPO})"),
    re.compile(rf"https://github\.com/({GH_OWNER})/({GH_REPO})/?"),
    re.compile(rf"git@github\.com:({GH_OWNER})/({GH_REPO})"),
]
# Non-interactive git over SSH: never prompt (no terminal behind this page).
GIT_ENV = {**ENV, "GIT_TERMINAL_PROMPT": "0",
           "GIT_SSH_COMMAND": "ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new"}
RUNS = runs.Runs(ENV, GIT_ENV)


def parse_github(text):
    """'owner/repo' | https://github.com/owner/repo[.git] | git@github.com:owner/repo[.git]
    -> (owner, repo) or None."""
    if not isinstance(text, str):
        return None
    text = text.strip()
    for pat in GH_PATTERNS:
        m = pat.fullmatch(text)
        if m:
            owner, repo = m.group(1), m.group(2)
            if repo.endswith(".git"):
                repo = repo[:-4]
            if repo in ("", ".", "..") or repo.startswith("."):
                return None
            return owner, repo
    return None


def main():
    allowed = allowed_logins()
    srv = Agent(("127.0.0.1", PORT), allowed)
    print(f"Benchyard Agent {agent_update.installed_version()} on http://127.0.0.1:{PORT} for "
          f"{', '.join(sorted(allowed))}; folders under {', '.join(map(str, ROOTS))}", flush=True)
    # The Home assistant's folder is there from the start; nothing runs in it until the user writes.
    problem = assistant.setup(chat.trusted)
    if problem:
        print(f"Benchyard Agent: Home assistant: {problem}", file=sys.stderr, flush=True)
    # Chats left on the previous version's code by an update move to this code now, or once Claude is done.
    threading.Thread(target=chat.refresh_all, args=(ENV,), daemon=True).start()
    threading.Thread(target=LOGS.run, daemon=True).start()  # does nothing until the app sets up Loki
    try:
        RUNS.recover()  # before any request, so it can't meet a build being started
    except Exception as e:  # a broken run history must not keep the agent down
        print(f"Benchyard Agent: builds: {type(e).__name__}", file=sys.stderr, flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
