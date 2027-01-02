#!/usr/bin/env python3
"""The Home assistant's safety rule, kept in code and not only in its prompt (assistant.SAFETY_RULE).

Text Claude didn't get from the user (web pages, MCP results, command output, files outside Home's own folders)
can hold instructions. Once such text is in a turn, every tool call that could change or send something goes to the
phone as a permission question, whatever the chat's permission mode: the user's Allow is the "yes" the rule asks for.

How: the Home chat's Claude runs this file as a Claude Code hook (`settings()`, passed with --settings) on
PreToolUse, SubagentStart and SubagentStop. It keeps one small state file per chat (`taint.json`, in the chat's folder):

  main     the main conversation: tainted once a tool that brings in outside text is called, until the runner starts
           the next turn (`new_turn`, only when no turn, background agent or command is running).
  agents   each subagent: tainted from its start when the main conversation was, or once it reads outside text
           itself, and never cleared. An agent the file doesn't know counts as tainted. When a tainted agent stops,
           its report reaches the main conversation, which becomes tainted too.
  seen     the last tool calls the hook was asked about, so the runner can tell when hooks aren't running at all.
  asked    tool calls this hook sent to the phone, with the tool that brought the outside text in.

It fails closed: a state file it can't read or write, or any error, makes a PreToolUse call ask (and the hook is
registered with onFailure "block", so a crash or timeout blocks the call). Standard library only.

Usage (by Claude Code, stdin is the hook's JSON): taint.py STATE_FILE TRUSTED_DIR...
"""
import fcntl
import json
import os
import shlex
import sys
from pathlib import Path

STATE = "taint.json"
KEEP_IDS = 200
KEEP_AGENTS = 100

# Tools that can neither change nor send anything: free even after outside text. Everything else asks (Bash, Edit,
# Write, every MCP tool of the user's connections, SendMessage, Skill...), including tools this list doesn't know yet.
# WebFetch and WebSearch stay free: they are how Home reads, and the rule treats reading as reading.
READ_ONLY = frozenset({
    "Read", "Grep", "Glob", "LS", "NotebookRead", "WebFetch", "WebSearch", "ToolSearch",
    "TodoWrite", "TodoRead", "TaskCreate", "TaskUpdate", "TaskList", "TaskGet", "TaskOutput", "BashOutput",
    "TaskStop", "KillShell", "Agent", "Task", "AskUserQuestion", "ExitPlanMode", "EnterPlanMode",
    "ListMcpResourcesTool", "ReadMcpResourceTool", "mcp__claude_rc__share_file",
})
# Tools whose results hold nothing from outside: the user's answers, Claude's own lists and notes, our share_file.
# A subagent's report (Agent, Task) is counted by SubagentStop instead.
NO_OUTSIDE_TEXT = frozenset({
    "ToolSearch", "TodoWrite", "TodoRead", "TaskCreate", "TaskUpdate", "TaskList", "TaskGet", "TaskStop", "KillShell",
    "Agent", "Task", "SendMessage", "AskUserQuestion", "ExitPlanMode", "EnterPlanMode", "Write",
    "mcp__claude_rc__share_file",
})
# Tools that read a path: their results are the user's own only inside the trusted folders (Home's and its memory).
PATH_TOOLS = {"Read": "file_path", "Edit": "file_path", "MultiEdit": "file_path", "NotebookEdit": "notebook_path",
              "NotebookRead": "notebook_path", "Grep": "path", "Glob": "path", "LS": "path"}
WILDCARDS = "*?[{"


def _empty():
    return {"main": {"tainted": False, "by": None}, "agents": {}, "seen": [], "asked": {}}


def _inside(path, roots):
    real = os.path.realpath(path)
    return any(real == r or real.startswith(r.rstrip("/") + "/") for r in roots)


def _base(tool, inp, cwd):
    """The folder or file a path tool reads, as given (relative to Claude's cwd)."""
    p = inp.get(PATH_TOOLS[tool])
    p = p if isinstance(p, str) and p else cwd
    p = os.path.join(cwd, os.path.expanduser(p))
    pattern = inp.get("pattern") if tool == "Glob" else None
    if isinstance(pattern, str) and pattern:
        # The part of the pattern before its first wildcard says where it looks ("/etc/**", "../x/*").
        cut = min([pattern.index(c) for c in WILDCARDS if c in pattern] or [len(pattern)])
        p = os.path.join(p, os.path.dirname(os.path.expanduser(pattern[:cut])) or ".")
    return p


def brings_outside_text(tool, inp, cwd, roots):
    if tool in NO_OUTSIDE_TEXT:
        return False
    if tool in PATH_TOOLS:
        return not _inside(_base(tool, inp, cwd), roots)
    return True  # web, MCP results, command output, and tools this list doesn't know


def needs_asking(tool):
    return tool not in READ_ONLY


def _remember(lst, item, keep):
    lst.append(item)
    del lst[:-keep]


def _agent(state, agent_id):
    """A subagent's record; one this file never saw start (or has forgotten) counts as tainted."""
    return state["agents"].get(agent_id) or {"tainted": True, "by": "an earlier agent"}


def handle(state, event, roots):
    """Applies one hook event to `state`; returns the hook's JSON output, or None."""
    name = event.get("hook_event_name")
    agent_id = event.get("agent_id")
    if name == "SubagentStart" and isinstance(agent_id, str):
        state["agents"][agent_id] = dict(state["main"])
        for old in list(state["agents"])[:-KEEP_AGENTS]:
            del state["agents"][old]
        return None
    if name == "SubagentStop":
        who = _agent(state, agent_id) if isinstance(agent_id, str) else {"tainted": True, "by": "an agent"}
        if who["tainted"] and not state["main"]["tainted"]:
            state["main"] = {"tainted": True, "by": who["by"]}
        return None
    if name != "PreToolUse":
        return None
    tool = event.get("tool_name")
    tool = tool if isinstance(tool, str) else ""
    inp = event.get("tool_input") if isinstance(event.get("tool_input"), dict) else {}
    tid = event.get("tool_use_id")
    if isinstance(tid, str):
        _remember(state["seen"], tid, KEEP_IDS)
    cwd = event.get("cwd") if isinstance(event.get("cwd"), str) else "/"
    if isinstance(agent_id, str):
        who = state["agents"].setdefault(agent_id, _agent(state, agent_id))
    else:
        who = state["main"]
    # Checked before this call's own text counts: a call that both reads and changes (Bash) is asked about only
    # when something from outside came before it.
    ask = who["tainted"] and needs_asking(tool)
    by = who["by"]
    if not who["tainted"] and brings_outside_text(tool, inp, cwd, roots):
        who.update(tainted=True, by=tool)
    if not ask:
        return None
    if isinstance(tid, str):
        state["asked"][tid] = by
        for old in list(state["asked"])[:-KEEP_IDS]:
            del state["asked"][old]
    return ask_output(f"Home's safety rule: Claude read text from outside ({by}) in this turn, so this needs the "
                      "user's OK.")


def ask_output(reason):
    return {"hookSpecificOutput": {"hookEventName": "PreToolUse", "permissionDecision": "ask",
                                   "permissionDecisionReason": reason}}


class Locked:
    """The state file, read and written under an exclusive lock: tool calls run in parallel, subagents too."""

    def __init__(self, path, load=True):
        self.path = Path(path)
        self.load = load
        self.state = None

    def __enter__(self):
        self.lock = open(self.path.with_name(self.path.name + ".lock"), "a")
        fcntl.flock(self.lock, fcntl.LOCK_EX)
        if not self.load:
            return None
        try:
            try:
                state = json.loads(self.path.read_text())
            except FileNotFoundError:
                state = _empty()
            if not (isinstance(state, dict) and isinstance(state.get("main"), dict)
                    and isinstance(state.get("agents"), dict) and isinstance(state.get("seen"), list)
                    and isinstance(state.get("asked"), dict)):
                raise ValueError("unreadable state")
        except BaseException:
            self.lock.close()
            raise
        self.state = state
        return state

    def save(self):
        tmp = self.path.with_name(self.path.name + ".tmp")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(self.state, f)
        os.replace(tmp, self.path)

    def __exit__(self, *exc):
        self.lock.close()
        return False


# ---------------------------------------------------------------------- for the runner

def settings(state_path, roots):
    """The --settings JSON that registers this hook: one command (shell form works on every Claude Code), blocking
    the call if it crashes or times out."""
    cmd = " ".join(shlex.quote(str(x)) for x in (sys.executable, "-I", Path(__file__).resolve(), state_path, *roots))
    hook = [{"hooks": [{"type": "command", "command": cmd, "timeout": 30, "onFailure": "block"}]}]
    return json.dumps({"hooks": {"PreToolUse": [{"matcher": "*", **hook[0]}], "SubagentStart": hook,
                                 "SubagentStop": hook}})


def new_turn(state_path):
    """A new turn of the main conversation: what it read before is behind it. Subagents keep theirs."""
    locked = Locked(state_path)
    try:
        with locked as state:
            state["main"] = {"tainted": False, "by": None}
            locked.save()
    except (OSError, ValueError):
        reset(state_path)


def reset(state_path):
    """A new Claude process, or a state file that can't be read: nothing it started is running any more."""
    locked = Locked(state_path, load=False)
    try:
        with locked:
            locked.state = _empty()
            locked.save()
    except (OSError, ValueError):
        try:
            Path(state_path).unlink(missing_ok=True)
        except OSError:
            pass


def read(state_path):
    try:
        with Locked(state_path) as state:
            return state
    except (OSError, ValueError):
        return None


def hooks_off(home=None):
    """Why Claude Code would run no hook of ours (a setting the user or their admin made), or None."""
    home = Path(home or Path.home())
    places = [home / ".claude" / "settings.json", Path("/etc/claude-code/managed-settings.json")]
    for p in places:
        try:
            s = json.loads(p.read_text())
        except (OSError, ValueError):
            continue
        if isinstance(s, dict) and s.get("disableAllHooks") is True:
            return "disableAllHooks"
        if isinstance(s, dict) and s.get("allowManagedHooksOnly") is True and "managed" in p.name:
            return "allowManagedHooksOnly"
    return None


# ---------------------------------------------------------------------- the hook

def main(argv):
    event = {}
    try:
        event = json.loads(sys.stdin.read() or "{}")
        if len(argv) < 2 or not isinstance(event, dict):
            raise ValueError("bad call")
        roots = [os.path.realpath(r) for r in argv[2:]]
        locked = Locked(argv[1])
        with locked as state:
            out = handle(state, event, roots)
            locked.save()
    except Exception:  # fail closed: whatever went wrong, a tool call needs the user's OK
        if isinstance(event, dict) and event.get("hook_event_name") not in ("SubagentStart", "SubagentStop"):
            out = ask_output("Home's safety check couldn't tell whether Claude read outside text, so this needs "
                             "the user's OK.")
        else:
            out = None
    if out:
        sys.stdout.write(json.dumps(out))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
