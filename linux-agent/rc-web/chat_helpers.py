"""Helpers: the agents and background commands Claude starts in an in-app chat (feature `helpers`, API.md).

The runner (chat_runner.py) keeps one record per helper from Claude Code's task messages (system task_started,
task_progress, task_notification) and the helper's own messages (those with a parent_tool_use_id), writes them to
helpers.json (replaced, never appended) and logs a `helper` event whenever a record changes in a way the app shows.
A helper's own messages go to helpers/<id>.jsonl, in the shape of Claude Code's transcripts, so the agent can read a
helper's log from either: Claude Code's own transcript of the helper when it has one, else that file.

Stdlib only, no shell: every value here comes from Claude's output and is only ever parsed and cut to length.
"""
import json
import os
import re
import time
from pathlib import Path

HELPER_ID = re.compile(r"[A-Za-z0-9_-]{1,80}")
STEP_CHARS = 160
SUMMARY_CHARS = 600
TEXT_CHARS = 2000
RESULT_CHARS = 400
# A helper's step changes with every tool it runs; the app ticks its own clock, so a `helper` event for a new step
# is logged at most this often (start and end always are). Each event is fsynced into the chat's history.
STEP_EVERY = 5.0
MAX_LOG_BYTES = 4 * 1024 * 1024     # per helper file the runner writes; later messages are dropped
READ_TAIL_BYTES = 4 * 1024 * 1024   # of a log, read from its end
MAX_LINES = 500                      # per GET chat/helper page
KEEP = 50                            # finished helpers kept in helpers.json (running ones always are)
STATES = ("running", "completed", "failed", "stopped")


def kind_of(task_type):
    t = str(task_type or "")
    if "agent" in t or "teammate" in t:
        return "agent"
    if "bash" in t or "shell" in t or "monitor" in t:
        return "command"
    return "task"


def clip(text, n):
    text = " ".join(str(text or "").split())
    return text if len(text) <= n else text[:n - 1] + "…"


def new(task_id, tool, task_type, description, now=None):
    now = time.time() if now is None else now
    return {"id": task_id, "tool": tool if isinstance(tool, str) and tool else None, "kind": kind_of(task_type),
            "description": clip(description, STEP_CHARS) or "Helper", "state": "running", "step": "",
            "tools": 0, "started": round(now, 3), "ended": None, "summary": ""}


def public(h):
    """What the app gets (the `helper` event's fields, GET chat/helper's `helper`)."""
    return {k: h.get(k) for k in ("id", "tool", "kind", "description", "state", "step", "tools", "started", "ended",
                                  "summary")}


def _result_text(content):
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return " ".join(str(b.get("text") or "") for b in content if isinstance(b, dict) and b.get("type") == "text")
    return ""


def slim(msg):
    """A helper's stream-json message cut down for its log file: text, tool calls and tool results, nothing else."""
    t = msg.get("type")
    if t not in ("assistant", "user"):
        return None
    content = (msg.get("message") or {}).get("content")
    if isinstance(content, str):
        content = [{"type": "text", "text": content}]
    if not isinstance(content, list):
        return None
    keep = []
    for b in content:
        if not isinstance(b, dict):
            continue
        if b.get("type") == "text" and str(b.get("text") or "").strip():
            keep.append({"type": "text", "text": str(b["text"])[:TEXT_CHARS]})
        elif b.get("type") == "tool_use":
            keep.append({"type": "tool_use", "id": b.get("id"), "name": str(b.get("name") or "tool")[:80],
                         "input": b.get("input") if isinstance(b.get("input"), dict) else {}})
        elif b.get("type") == "tool_result":
            keep.append({"type": "tool_result", "tool_use_id": b.get("tool_use_id"), "is_error": bool(b.get("is_error")),
                         "content": _result_text(b.get("content"))[:RESULT_CHARS]})
    if not keep:
        return None
    return {"type": t, "timestamp": time.time(), "message": {"role": t, "content": keep}}


def _when(obj):
    ts = obj.get("timestamp")
    if isinstance(ts, (int, float)):
        return float(ts)
    if isinstance(ts, str):
        try:
            from datetime import datetime
            return datetime.fromisoformat(ts.replace("Z", "+00:00")).timestamp()
        except ValueError:
            pass
    return 0.0


def lines_of(objs, summary):
    """A helper's log as the app shows it, from transcript-shaped objects: one line per text, tool call and failed
    tool (a tool that worked adds nothing a person reads). `summary` is tool_summary from chat_runner."""
    out = []
    names = {}
    for o in objs:
        if not isinstance(o, dict) or o.get("type") not in ("assistant", "user"):
            continue
        content = (o.get("message") or {}).get("content")
        if isinstance(content, str):
            content = [{"type": "text", "text": content}] if o.get("type") == "assistant" else []
        if not isinstance(content, list):
            continue
        t = round(_when(o), 3)
        for b in content:
            if not isinstance(b, dict):
                continue
            if b.get("type") == "text" and o.get("type") == "assistant" and str(b.get("text") or "").strip():
                out.append({"t": t, "kind": "text", "text": str(b["text"]).strip()[:TEXT_CHARS]})
            elif b.get("type") == "tool_use":
                line = summary(str(b.get("name") or "tool"), b.get("input"))
                names[b.get("id")] = line
                out.append({"t": t, "kind": "tool", "text": line[:STEP_CHARS + 80]})
            elif b.get("type") == "tool_result" and b.get("is_error"):
                why = clip(_result_text(b.get("content")), RESULT_CHARS)
                out.append({"t": t, "kind": "error", "text": why or "The tool failed."})
    for i, line in enumerate(out, 1):
        line["n"] = i
    return out


def read_objects(path):
    """Transcript-shaped JSON lines from the end of `path` (a torn first or last line is skipped)."""
    try:
        with open(path, "rb") as f:
            f.seek(0, os.SEEK_END)
            size = f.tell()
            f.seek(max(0, size - READ_TAIL_BYTES))
            data = f.read()
    except OSError:
        return []
    if size > READ_TAIL_BYTES:
        data = data.split(b"\n", 1)[-1]
    objs = []
    for raw in data.splitlines():
        try:
            objs.append(json.loads(raw))
        except ValueError:
            continue
    return objs


def transcript(project_dir, session, task_id):
    """Claude Code's own record of a helper agent, when it keeps one: <project>/<session>/subagents/agent-<id>.jsonl."""
    if not (isinstance(session, str) and session and HELPER_ID.fullmatch(task_id or "")):
        return None
    p = Path(project_dir) / session / "subagents" / f"agent-{task_id}.jsonl"
    return p if p.is_file() else None
