"""Which Claude Code sessions on this machine need you: read-only, from ~/.claude.

A live `claude` writes a roster file (`sessions/<pid>.json`: pid, sessionId, cwd, status, waitingFor) and a
transcript (`projects/<encoded cwd>/<sessionId>.jsonl`). The state comes from the roster; the question text comes
from the transcript's tail. Both are written by other processes while we read, so every parse tolerates
garbage, and reads are bounded (tail only, size caps). Nothing here talks to a shell or takes request data.

States: `needs_you` (reason `permission`, `question` or `input`), `working`, `idle`, `gone` (the process ended).
"""
import json
import os
import re
from pathlib import Path

TAIL_BYTES = 64 * 1024      # the end of a transcript holds the pending question; never read more
MAX_ROSTER_FILES = 200
MAX_ROSTER_BYTES = 64 * 1024
MAX_TEXT = 600
MAX_SESSIONS = 100

NEEDS_YOU, WORKING, IDLE, GONE = "needs_you", "working", "idle", "gone"

# `waitingFor` is an open set of strings; these keywords mean the CLI is blocked on a dialog/permission.
PERMISSION_WORDS = ("permission", "dialog", "trust", "login", "auth")
QUESTION_TOOLS = ("AskUserQuestion", "ExitPlanMode")
_URL_RE = re.compile(r"\S+://\S+|\bwww\.\S+")


def config_roots():
    roots = [Path("~/.claude").expanduser()]
    extra = os.environ.get("CLAUDE_CONFIG_DIR", "").strip()
    if extra and Path(extra).expanduser() not in roots:
        roots.append(Path(extra).expanduser())
    return roots


def pid_alive(pid):
    if not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:  # 0 and negatives mean process groups to kill()
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False
    return True


def encode_cwd(cwd):
    """The CLI's transcript folder name: every non-alphanumeric character becomes `-`."""
    return re.sub(r"[^a-zA-Z0-9]", "-", cwd)


def clip(text, limit=MAX_TEXT):
    """One line of at most `limit` characters, or None, for a value of any type."""
    if not isinstance(text, str) or not text.strip():
        return None
    text = " ".join(text.split())
    return text if len(text) <= limit else text[: limit - 1] + "…"


def _seconds(ms):
    return ms / 1000.0 if isinstance(ms, (int, float)) and not isinstance(ms, bool) else None


def read_roster(roots=None):
    """Well-formed roster entries (dicts) from every root. Never raises."""
    out, seen = [], set()
    for root in (roots if roots is not None else config_roots()):
        try:
            files = sorted((Path(root) / "sessions").glob("*.json"))[:MAX_ROSTER_FILES]
        except OSError:
            continue
        for f in files:
            try:
                with open(f, "rb") as fh:
                    data = json.loads(fh.read(MAX_ROSTER_BYTES))
            except (OSError, ValueError):
                continue
            if not isinstance(data, dict):
                continue
            pid, sid, cwd = data.get("pid"), data.get("sessionId"), data.get("cwd")
            if not (isinstance(pid, int) and not isinstance(pid, bool) and isinstance(sid, str) and sid
                    and isinstance(cwd, str) and cwd and re.fullmatch(r"[A-Za-z0-9_-]+", sid)):
                continue
            if (pid, sid) in seen:
                continue
            seen.add((pid, sid))
            status, waiting = data.get("status"), data.get("waitingFor")
            out.append({
                "pid": pid, "sessionId": sid, "cwd": cwd, "root": Path(root),
                "name": clip(data.get("name"), 120),
                "status": status if isinstance(status, str) else None,
                "waitingFor": waiting if isinstance(waiting, str) and waiting else None,
                "statusUpdatedAt": _seconds(data.get("statusUpdatedAt")),
            })
    return out


def tail_objects(path, nbytes=TAIL_BYTES):
    """JSON objects from the last `nbytes` of a JSONL file; the partial first line and bad lines are skipped."""
    try:
        with open(path, "rb") as fh:
            fh.seek(0, os.SEEK_END)
            size = fh.tell()
            if size > nbytes:
                fh.seek(size - nbytes)
                fh.readline()
            else:
                fh.seek(0)
            raw = fh.read(nbytes + 1)
    except OSError:
        return []
    objs = []
    for line in raw.decode("utf-8", errors="replace").splitlines():
        try:
            obj = json.loads(line)
        except ValueError:
            continue
        if isinstance(obj, dict):
            objs.append(obj)
    return objs


def _tool_summary(name, inp):
    """What a tool call wants to do, as one clipped line: `Bash: npm test`."""
    inp = inp if isinstance(inp, dict) else {}
    detail = None
    for key in ("command", "file_path", "path", "url", "pattern", "description"):
        detail = clip(inp.get(key), 300)
        if detail:
            break
    return f"{name}: {detail}" if detail else str(name)


def recap_from(objs):
    """{title, lastText, lastTool, pending, question}: the tail reduced to what matters.

    `pending` is the last tool call with no result after it (a permission prompt sits on exactly that);
    `question` is the CLI's own question (AskUserQuestion / ExitPlanMode) when that is what is pending."""
    r = {"title": None, "lastText": None, "pending": None, "askTool": None, "question": None}
    open_tools = {}
    for o in objs:
        kind = o.get("type")
        if kind == "ai-title":
            r["title"] = clip(o.get("aiTitle"), 200) or r["title"]
            continue
        if o.get("isSidechain"):
            continue
        message = o.get("message")
        content = message.get("content") if isinstance(message, dict) else None
        if not isinstance(content, list):
            continue
        for b in content:
            if not isinstance(b, dict):
                continue
            if kind == "assistant" and b.get("type") == "text":
                r["lastText"] = clip(b.get("text")) or r["lastText"]
            elif kind == "assistant" and b.get("type") == "tool_use" and isinstance(b.get("name"), str):
                open_tools[str(b.get("id"))] = (b["name"], b.get("input"))
            elif kind == "user" and b.get("type") == "tool_result":
                open_tools.pop(str(b.get("tool_use_id")), None)
            elif kind == "user" and b.get("type") == "text":
                r["lastText"] = None  # the user spoke after it: any earlier question was answered
    if open_tools:
        name, inp = list(open_tools.values())[-1]
        r["pending"] = _tool_summary(name, inp)
        if name in QUESTION_TOOLS:
            r["askTool"] = name
            r["question"] = _ask_text(name, inp)
    return r


def _ask_text(name, inp):
    inp = inp if isinstance(inp, dict) else {}
    if name == "AskUserQuestion":
        qs = inp.get("questions")
        if isinstance(qs, list) and qs and isinstance(qs[0], dict):
            return clip(qs[0].get("question"))
        return clip(inp.get("question"))
    return clip(inp.get("plan")) or "Approve this plan?"


def looks_like_question(text):
    """Did the last message end asking something? URLs are dropped first: a `?from=` query is not a question."""
    if not text:
        return False
    cleaned = _URL_RE.sub(" ", text).rstrip()
    if cleaned.endswith("?"):
        return True
    return any(line.rstrip().endswith("?") for line in cleaned.splitlines()[-6:])


def _transcript(roots, cwd, sid):
    for root in roots:
        p = Path(root) / "projects" / encode_cwd(cwd) / f"{sid}.jsonl"
        try:
            if p.is_file():
                return p
        except OSError:
            pass
    return None


def _mtime(p):
    try:
        return p.stat().st_mtime
    except OSError:
        return None


def _reason(waiting_for):
    if waiting_for and any(w in waiting_for.lower() for w in PERMISSION_WORDS):
        return "permission"
    return "input"


def watch(roots=None, alive=pid_alive):
    """One dict per conversation (several processes may share a sessionId):
    sessionId, cwd, name, state, reason, question, waitingSince. Ordered: needs you first, longest-waiting first."""
    roots = roots if roots is not None else config_roots()
    groups = {}
    for e in read_roster(roots):
        groups.setdefault(e["sessionId"], []).append(e)
    out = []
    for sid, entries in list(groups.items())[:MAX_SESSIONS]:
        live = [e for e in entries if alive(e["pid"])]
        head = (live or entries)[0]
        item = {"sessionId": sid, "cwd": head["cwd"], "name": head["name"], "state": GONE,
                "reason": None, "question": None, "waitingSince": None}
        if live:
            path = _transcript([e["root"] for e in live] + roots, head["cwd"], sid)
            recap = recap_from(tail_objects(path)) if path else recap_from([])
            item["name"] = item["name"] or recap["title"]
            waiting = next((e for e in live if e["waitingFor"]), None)
            statuses = {e["status"] for e in live}
            reason = None
            if waiting:
                reason = _reason(waiting["waitingFor"])
            elif "waiting" in statuses:
                reason = "input"
            elif "busy" not in statuses and "shell" not in statuses and path:
                if recap["askTool"] or (recap["pending"] is None and looks_like_question(recap["lastText"])):
                    reason = "question"
            if reason:
                item["state"], item["reason"] = NEEDS_YOU, reason
                question = recap["question"] or recap["pending"] or recap["lastText"]
                if recap["askTool"] and reason == "input":
                    item["reason"] = "question"
                item["question"] = question
                since = (waiting or head)["statusUpdatedAt"] if (waiting or "waiting" in statuses) else None
                item["waitingSince"] = since or (_mtime(path) if path else None)
            elif "busy" in statuses or "shell" in statuses:
                item["state"] = WORKING
            else:
                item["state"] = IDLE
        out.append(item)
    out.sort(key=lambda s: (s["state"] != NEEDS_YOU, s["waitingSince"] or 0))
    return out


def _proc_cmdline(pid):
    try:
        with open(f"/proc/{pid}/cmdline", "rb") as fh:
            return fh.read(64 * 1024).split(b"\0")
    except OSError:
        return []


def _proc_ppid(pid):
    try:
        with open(f"/proc/{pid}/stat", "rb") as fh:
            stat = fh.read(4096)
        return int(stat[stat.rindex(b")") + 2:].split()[1])  # after "(comm)": state, then ppid
    except (OSError, ValueError, IndexError):
        return None


def _is_remote_control(argv):
    return b"remote-control" in argv or b"--remote-control" in argv


def holders(session_id, roots=None, alive=pid_alive, cmdline=_proc_cmdline, ppid=_proc_ppid):
    """How a conversation is open on this PC right now, from the live roster entries that name it: a set of
    `remote_control` (a `claude remote-control` process or one of its children, or `--remote-control`), `print`
    (`claude -p`: the app's own chats, scripts) and `terminal` (anything else: someone's interactive claude)."""
    kinds = set()
    for e in read_roster(roots if roots is not None else config_roots()):
        if e["sessionId"] != session_id or not alive(e["pid"]):
            continue
        argv = cmdline(e["pid"])
        if b"-p" in argv or b"--print" in argv:
            kinds.add("print")
            continue
        kind, p, hops = "terminal", e["pid"], 0
        while p and p > 1 and hops < 32:  # the process itself, or a Remote Control server that spawned it
            if _is_remote_control(cmdline(p)):
                kind = "remote_control"
                break
            p, hops = ppid(p), hops + 1
        kinds.add(kind)
    return kinds

