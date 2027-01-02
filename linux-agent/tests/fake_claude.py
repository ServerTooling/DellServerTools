#!/usr/bin/env python3
"""Stands in for `claude -p --input-format stream-json --output-format stream-json` in tests and CI.

It speaks the same stream-json lines Claude Code does (system init, stream_event deltas, assistant, user
tool_result, result), starts the MCP server from --mcp-config like Claude does, and answers with scripted replies,
so every part of the agent and the app can be tested end to end without an Anthropic account.

What it does with a user message (the text after the agent's mode line):
  * FAKE_CLAUDE_REPLIES (JSON file {"substring": "reply"}): the first matching reply, else
  * "permission"  asks approve for Bash `ls`, then says whether it was allowed;
  * "share"       writes report.txt in the folder and calls share_file;
  * "slow"        streams for ~10 s (FAKE_CLAUDE_SLOW_SECONDS), stopping early on an interrupt control_request;
  * "crash"       exits in the middle of the turn;
  * "background"  starts a background task and ends the turn; ~1 s later (FAKE_CLAUDE_BG_SECONDS) the task finishes
                  and Claude starts a turn by itself to report it, as Claude Code does for a task notification;
  * "handback"    the same with a subagent that hands its report back: that turn's origin is {"kind": "peer", …};
  * "tools <json>" calls each [name, input] of the JSON list in turn (an entry ["@agent", id, [...]] runs its calls as
                  subagent `id`, with SubagentStart/SubagentStop), running the --settings hooks as Claude Code does:
                  PreToolUse "deny" (or a failing hook with onFailure "block") refuses the call, "ask" sends it to
                  approve, else it runs without asking (whatever the mode). FAKE_CLAUDE_NO_HOOKS: hooks don't run, as
                  with disableAllHooks. Then it says which calls ran;
  * "fold"        works ~1.5 s (FAKE_CLAUDE_FOLD_SECONDS) and takes in every message that arrived meanwhile, answering
                  them all in one turn with one result, as Claude Code does with a message sent mid-turn;
  * otherwise: in voice mode "<spoken>Yes, I can hear you.</spoken> You said: …", typed "You said: …".
A message that is only "/compact [instructions]" (no mode line) compacts like Claude Code 2.1 over stream-json:
system status "compacting", status with compact_result, init, compact_boundary {pre_tokens, post_tokens}, the
summary and "<local-command-stdout>" replayed as user messages with string content, then a result with zero usage
and `local_command: "compact"` (FAKE_CLAUDE_COMPACT_SECONDS long; FAKE_CLAUDE_COMPACT_FAIL: an error result and no
boundary instead).
Usage: every turn grows the conversation by FAKE_CLAUDE_TURN_TOKENS (default 1000) from FAKE_CLAUDE_BASE_TOKENS
(default 3000), reported like Claude Code: each assistant message's usage is that API call's, the result's usage adds
up the turn's calls and lists the last one in `iterations`.
Like Claude Code 2.1, each result lists the `uuid`s of the user messages its turn took in (`user_message_uuids`;
FAKE_CLAUDE_NO_UUIDS: left out, as older versions do), and with CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS it says
system/session_state_changed "running" and "idle" (idle only once nothing is queued and no background task runs).
An interrupt control_request stops the turn (FAKE_CLAUDE_IGNORE_INTERRUPT: it doesn't), kills background tasks unless
it has `spare_background_tasks`, and drops queued messages with `cancel_queued`.
The MCP servers of a further --mcp-config file (the Home assistant's) are "pending" in system/init; an mcp_status
control_request then says "connected" when their command exists (or they have a url), else "failed" with an error that
quotes the whole entry, as a careless server would.
A build's brief (runs.py) is built: see build() for the words in the spec that make it go wrong.
Every argv and stdin message goes to FAKE_CLAUDE_LOG (JSON lines, with the time), when set.
"""
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
import uuid

LOG = os.environ.get("FAKE_CLAUDE_LOG")
out_lock = threading.Lock()
interrupt = threading.Event()


def log(kind, data):
    if LOG:
        with open(LOG, "a") as f:
            f.write(json.dumps({"kind": kind, "data": data, "pid": os.getpid(), "t": time.time()}) + "\n")


def emit(obj):
    with out_lock:
        sys.stdout.write(json.dumps(obj) + "\n")
        sys.stdout.flush()


def arg(name):
    a = sys.argv
    return a[a.index(name) + 1] if name in a else None


def other_servers():
    """{name: config} of the --mcp-config values after the first, read at start as Claude Code does."""
    a = sys.argv
    if "--mcp-config" not in a:
        return {}
    out = {}
    for v in a[a.index("--mcp-config") + 2:]:
        if v.startswith("--"):
            break
        with open(v) as f:
            out.update(json.load(f)["mcpServers"])
    return out


def mcp_status(servers):
    ok = {n: "url" in c or bool(shutil.which(c["command"])) for n, c in servers.items()}
    return [{"name": n, "status": "connected", "config": c} if ok[n] else
            {"name": n, "status": "failed", "config": c, "error": f"spawn {c['command']} ENOENT {json.dumps(c)}"}
            for n, c in servers.items()]


class Mcp:
    def __init__(self, config):
        server = next(iter(json.loads(config)["mcpServers"].values()))
        self.p = subprocess.Popen([server["command"], *server.get("args", [])], stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, text=True)
        self.n = 0
        self.call("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                 "clientInfo": {"name": "fake-claude", "version": "0"}})
        self.p.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}) + "\n")
        self.p.stdin.flush()

    def call(self, method, params):
        self.n += 1
        self.p.stdin.write(json.dumps({"jsonrpc": "2.0", "id": self.n, "method": method, "params": params}) + "\n")
        self.p.stdin.flush()
        while True:
            resp = json.loads(self.p.stdout.readline())
            if resp.get("id") == self.n:
                return resp

    def tool(self, name, args):
        r = self.call("tools/call", {"name": name, "arguments": args})["result"]
        return r["content"][0]["text"]


def user_text(content):
    if isinstance(content, str):
        return content, 0
    texts = [b.get("text", "") for b in content if b.get("type") == "text"]
    images = sum(1 for b in content if b.get("type") == "image")
    return "\n".join(texts), images


BASE_TOKENS = int(os.environ.get("FAKE_CLAUDE_BASE_TOKENS", "3000"))
TURN_TOKENS = int(os.environ.get("FAKE_CLAUDE_TURN_TOKENS", "1000"))
context = {"tokens": BASE_TOKENS, "calls": []}


def call_usage():
    """One API call's usage: most of the conversation from the cache, as Claude Code's calls are."""
    n = context["tokens"]
    u = {"input_tokens": 3, "cache_read_input_tokens": n - 503, "cache_creation_input_tokens": 500, "output_tokens": 20}
    context["calls"].append(u)
    return u


def turn_usage():
    calls, context["calls"] = context["calls"] or [call_usage()], []
    total = {k: sum(c[k] for c in calls) for k in calls[0]}
    return {**total, "iterations": [{**calls[-1], "type": "message"}]}


def reply_text(say, sid):
    msg_id = "msg_" + uuid.uuid4().hex[:12]
    emit({"type": "stream_event", "session_id": sid, "parent_tool_use_id": None,
          "event": {"type": "message_start", "message": {"id": msg_id}}})
    emit({"type": "stream_event", "session_id": sid, "parent_tool_use_id": None,
          "event": {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}}})
    for word in say.split(" "):
        emit({"type": "stream_event", "session_id": sid, "parent_tool_use_id": None,
              "event": {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": word + " "}}})
    emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": None,
          "message": {"id": msg_id, "role": "assistant", "content": [{"type": "text", "text": say}],
                      "usage": call_usage()}})


def tool_use(name, inp, sid, result="ok", error=False, tid=None):
    tid = tid or "toolu_" + uuid.uuid4().hex[:12]
    emit({"type": "assistant", "session_id": sid, "parent_tool_use_id": None,
          "message": {"id": "msg_" + tid, "role": "assistant", "usage": call_usage(),
                      "content": [{"type": "tool_use", "id": tid, "name": name, "input": inp}]}})
    emit({"type": "user", "session_id": sid, "parent_tool_use_id": None,
          "message": {"role": "user", "content": [{"type": "tool_result", "tool_use_id": tid, "content": result,
                                                    "is_error": error}]}})


def hooks(event):
    """Runs the --settings hooks for one event like Claude Code: (decision or None). A failing hook with onFailure
    "block" is a deny; another failing one is ignored."""
    if os.environ.get("FAKE_CLAUDE_NO_HOOKS") or not arg("--settings"):
        return None
    name = event["hook_event_name"]
    decisions = []
    for group in json.loads(arg("--settings")).get("hooks", {}).get(name, []):
        m = group.get("matcher", "*")
        if name == "PreToolUse" and m not in ("*", "", event.get("tool_name")):
            continue
        for h in group["hooks"]:
            try:
                p = subprocess.run(["sh", "-c", h["command"]], input=json.dumps(event), capture_output=True, text=True,
                                   timeout=h.get("timeout", 600))
                failed = p.returncode not in (0, 2)
            except subprocess.TimeoutExpired:
                failed, p = True, None
            if failed:
                if h.get("onFailure") == "block":
                    decisions.append("deny")
                continue
            if p.returncode == 2:
                decisions.append("deny")
                continue
            out = json.loads(p.stdout) if p.stdout.strip() else {}
            d = (out.get("hookSpecificOutput") or {}).get("permissionDecision")
            if d:
                decisions.append(d)
    for d in ("deny", "ask", "allow"):
        if d in decisions:
            return d
    return None


def run_tools(calls, sid, mcp_config, state, agent=None):
    """The "tools" message: returns the names of the calls that ran."""
    ran = []
    base = {"session_id": sid, "cwd": os.getcwd(), "transcript_path": "/dev/null", "permission_mode": state["mode"]}
    for call in calls:
        if call[0] == "@agent":
            hooks({**base, "hook_event_name": "SubagentStart", "agent_id": call[1], "agent_type": "general-purpose"})
            ran += [f"{call[1]}:{n}" for n in run_tools(call[2], sid, mcp_config, state, agent=call[1])]
            hooks({**base, "hook_event_name": "SubagentStop", "agent_id": call[1], "agent_type": "general-purpose",
                   "stop_hook_active": False, "last_assistant_message": "done"})
            continue
        name, inp = call
        tid = "toolu_" + uuid.uuid4().hex[:12]
        ev = {**base, "hook_event_name": "PreToolUse", "tool_name": name, "tool_input": inp, "tool_use_id": tid,
              **({"agent_id": agent, "agent_type": "general-purpose"} if agent else {})}
        d = hooks(ev)
        if d == "ask":
            state["mcp"] = state["mcp"] or Mcp(mcp_config)
            answer = json.loads(state["mcp"].tool("approve", {"tool_name": name, "input": inp, "tool_use_id": tid}))
            d = "allow" if answer["behavior"] == "allow" else "deny"
        if d == "deny":
            if not agent:
                tool_use(name, inp, sid, "refused", error=True, tid=tid)
            continue
        if not agent:
            tool_use(name, inp, sid, "some text", tid=tid)
        ran.append(name)
    return ran


NO_UUIDS = bool(os.environ.get("FAKE_CLAUDE_NO_UUIDS"))
STATE_EVENTS = bool(os.environ.get("CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS"))
taken = []        # uuids of the user messages the turn running now took in
bg_tasks = {}     # task_id -> task, while running
state = {"now": "idle"}


def say_state(new, sid):
    if STATE_EVENTS and state["now"] != new:
        state["now"] = new
        emit({"type": "system", "subtype": "session_state_changed", "state": new, "session_id": sid})


def result(sid, ok=True, text="", **extra):
    uuids = {} if NO_UUIDS or not taken else {"user_message_uuid": taken[0], "user_message_uuids": list(taken)}
    emit({"type": "result", "subtype": "success" if ok else "error_during_execution", "is_error": not ok,
          "result": text, "session_id": sid, "usage": turn_usage(), **uuids, **extra})
    taken.clear()
    context["tokens"] += TURN_TOKENS


def compact(sid):
    emit({"type": "system", "subtype": "status", "status": "compacting", "session_id": sid})
    time.sleep(float(os.environ.get("FAKE_CLAUDE_COMPACT_SECONDS", "0.5")))
    zero = {"input_tokens": 0, "cache_creation_input_tokens": 0, "cache_read_input_tokens": 0, "output_tokens": 0,
            "iterations": []}
    if os.environ.get("FAKE_CLAUDE_COMPACT_FAIL"):
        emit({"type": "system", "subtype": "status", "status": None, "compact_result": "failed", "session_id": sid})
        emit({"type": "result", "subtype": "error_during_execution", "is_error": True, "num_turns": 0,
              "result": "Error during compaction: Not enough messages to compact.", "session_id": sid,
              "usage": zero, "local_command": "compact"})
        return
    pre, post = context["tokens"], 1200
    emit({"type": "system", "subtype": "status", "status": None, "compact_result": "success", "session_id": sid})
    emit({"type": "system", "subtype": "init", "session_id": sid, "cwd": os.getcwd(), "tools": []})
    emit({"type": "system", "subtype": "compact_boundary", "session_id": sid,
          "compact_metadata": {"trigger": "manual", "pre_tokens": pre, "post_tokens": post}})
    emit({"type": "user", "session_id": sid, "parent_tool_use_id": None, "isReplay": True, "message": {
        "role": "user", "content": "This session is being continued from a previous conversation. Summary: …"}})
    emit({"type": "user", "session_id": sid, "parent_tool_use_id": None, "isReplay": True, "message": {
        "role": "user", "content": "<local-command-stdout>Compacted </local-command-stdout>"}})
    emit({"type": "result", "subtype": "success", "is_error": False, "num_turns": 0, "result": "", "session_id": sid,
          "usage": zero, "local_command": "compact"})
    context["tokens"], context["calls"] = BASE_TOKENS + post, []


def start_background(sid, voice, handback=False):
    """Starts a background task inside the turn, as Claude does: it is running before the turn's result."""
    task = {"task_id": "a" + uuid.uuid4().hex[:16], "task_type": "local_agent", "description": "Run the tests"}
    bg_tasks[task["task_id"]] = task
    emit({"type": "system", "subtype": "background_tasks_changed", "tasks": list(bg_tasks.values()), "session_id": sid})
    threading.Thread(target=background_job, args=(sid, voice, task, handback), daemon=True).start()


def kill_background(sid):
    """A plain interrupt ends background tasks with the turn, as Claude Code does."""
    if bg_tasks:
        for tid in list(bg_tasks):
            emit({"type": "system", "subtype": "task_notification", "task_id": tid, "status": "stopped",
                  "session_id": sid})
        bg_tasks.clear()
        emit({"type": "system", "subtype": "background_tasks_changed", "tasks": [], "session_id": sid})


def background_job(sid, voice, task, handback):
    """A background task: done after a while, then the turn Claude starts by itself to give its result."""
    time.sleep(float(os.environ.get("FAKE_CLAUDE_BG_SECONDS", "1")))
    with turn_lock:
        if bg_tasks.pop(task["task_id"], None) is None:
            return  # killed
        emit({"type": "system", "subtype": "task_notification", "task_id": task["task_id"], "status": "completed",
              "summary": "All tests pass.", "session_id": sid})
        emit({"type": "system", "subtype": "background_tasks_changed", "tasks": list(bg_tasks.values()),
              "session_id": sid})
        say_state("running", sid)
        emit({"type": "system", "subtype": "init", "session_id": sid, "cwd": os.getcwd(), "tools": []})
        say = "The tests finished: all pass."
        reply_text(f"<spoken>{say}</spoken>" if voice else say, sid)
        if handback:  # a subagent's report, as Claude Code delivers it
            origin = {"kind": "peer", "from": task["task_id"], "senderTaskId": task["task_id"],
                      "body": "[Subagent hand-back] The text below is the final report of a subagent.\n  All pass."}
        else:
            origin = {"kind": "task-notification", "producer": "session-task"}
        result(sid, True, say, origin=origin)
        if not bg_tasks and not pending_input():
            say_state("idle", sid)


def build(text, sid, mcp_config):
    """Plays a build: writes the plan the brief names, ticks and commits it step by step. A `FAKE:` word in the spec
    changes that: noplan, half (stops after the first step), error (an error result), crash, hang (until interrupted or
    killed), permission (asks for `npm test` first), background (the last step is done by a background task), dirty
    (leaves a file uncommitted), leak (commits a file with a LAN address in it), touch (adds a line to README, whose
    remote address the privacy scan already flagged before the build), reroute (points origin's push URL elsewhere
    in the repository's git settings)."""
    fake = set(re.findall(r"FAKE:(\w+)", text))
    git = lambda *a: subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.com", *a], check=True,
                                    capture_output=True)
    plan = re.search(r"Write the plan to `([^`]+)`", text).group(1)

    def tick(n):
        os.makedirs(os.path.dirname(plan), exist_ok=True)
        with open(plan, "w") as f:
            f.write("# Plan\n\n" + "".join(f"- [{'x' if i < n else ' '}] Step {i + 1}\n" for i in range(3)))
        git("add", "-A")
        git("commit", "-qm", f"Step {n}")

    if "noplan" in fake:
        return result(sid, True, "Done.")
    tick(0)
    tool_use("Write", {"file_path": plan}, sid)
    if "permission" in fake:
        answer = json.loads(Mcp(mcp_config).tool("approve", {"tool_name": "Bash", "input": {"command": "npm test"},
                                                              "tool_use_id": "toolu_b"}))
        reply_text("Tests: " + answer["behavior"], sid)
    tick(1)
    if "crash" in fake:
        os._exit(3)
    if "hang" in fake:
        interrupt.wait(60)
    if "error" in fake:
        return result(sid, False, "usage limit reached")
    if "half" in fake:
        reply_text("I can't go on: the spec needs a database.", sid)
        return result(sid, True, "stopped")
    if "background" in fake:
        start_background(sid, False)
        threading.Timer(0.5, tick, (3,)).start()
        return result(sid, True, "waiting")
    if "reroute" in fake:
        git("config", "remote.origin.pushurl", os.path.abspath("elsewhere.git"))
    if "touch" in fake:
        with open("README", "a") as f:
            f.write("one more line\n")
    if "leak" in fake:
        with open("notes.txt", "w") as f:
            f.write("the server is at 192.168." + "1.20\n")  # split: this file is privacy-scanned too
    tick(3)
    if "dirty" in fake:
        with open("scratch.txt", "w") as f:
            f.write("left over\n")
    reply_text("Built it. All checks pass.", sid)
    result(sid, True, "Built it.")


pending_input = lambda: False  # main() points this at its input queue


turn_lock = threading.Lock()


def main():
    log("argv", sys.argv[1:])
    others = other_servers()
    sid = arg("--session-id") or arg("--resume") or str(uuid.uuid4())
    # Like Claude Code: Auto may not be available for the account (then it starts in default), and an older
    # Claude Code can't change the mode while it runs.
    no_auto = bool(os.environ.get("FAKE_CLAUDE_NO_AUTO"))
    mode_of = lambda m: "default" if (m == "auto" and no_auto) else m
    mode = mode_of(arg("--permission-mode") or "default")
    mcp_config = arg("--mcp-config")
    replies = {}
    if os.environ.get("FAKE_CLAUDE_REPLIES"):
        with open(os.environ["FAKE_CLAUDE_REPLIES"]) as f:
            replies = json.load(f)
    mcp = None
    queue = []
    cv = threading.Condition()

    def read_stdin():
        for line in sys.stdin:
            msg = json.loads(line)
            log("stdin", msg)
            if msg.get("type") == "control_request":
                sub = msg["request"].get("subtype")
                if sub == "interrupt":
                    if not os.environ.get("FAKE_CLAUDE_IGNORE_INTERRUPT"):
                        interrupt.set()
                    if not msg["request"].get("spare_background_tasks"):
                        kill_background(sid)
                    if msg["request"].get("cancel_queued"):
                        with cv:
                            queue[:] = [m for m in queue if m is None]
                if sub == "mcp_status":
                    emit({"type": "control_response", "response": {
                        "subtype": "success", "request_id": msg.get("request_id"),
                        "response": {"mcpServers": mcp_status(others)}}})
                    continue
                if sub == "set_permission_mode":
                    if os.environ.get("FAKE_CLAUDE_NO_MODE_CONTROL"):
                        emit({"type": "control_response", "response": {
                            "subtype": "error", "request_id": msg.get("request_id"), "error": "unsupported"}})
                        continue
                    new = mode_of(msg["request"].get("mode"))
                    emit({"type": "control_response", "response": {
                        "subtype": "success", "request_id": msg.get("request_id"), "response": {"mode": new}}})
                    emit({"type": "system", "subtype": "status", "status": None, "permissionMode": new,
                          "session_id": sid})
                    continue
                emit({"type": "control_response",
                      "response": {"subtype": "success", "request_id": msg.get("request_id")}})
                continue
            with cv:
                queue.append(msg)
                cv.notify()
        with cv:
            queue.append(None)
            cv.notify()

    global pending_input
    pending_input = lambda: any(m is not None for m in queue)
    threading.Thread(target=read_stdin, daemon=True).start()
    first = True
    held = False
    while True:
        if held:  # the last turn is over
            if not bg_tasks and not pending_input():
                say_state("idle", sid)
            turn_lock.release()
            held = False
        with cv:
            while not queue:
                cv.wait()
            msg = queue.pop(0)
        if msg is None:
            return 0
        turn_lock.acquire()  # one turn at a time, like Claude Code: a background task's turn waits for this one
        held = True
        say_state("running", sid)
        if msg.get("uuid"):
            taken.append(msg["uuid"])
        if first:
            emit({"type": "system", "subtype": "init", "session_id": sid, "cwd": os.getcwd(), "tools": [],
                  "permissionMode": mode, "mcp_servers": [{"name": n, "status": "pending"} for n in others]})
            first = False
        interrupt.clear()
        text, images = user_text(msg["message"]["content"])
        if text.startswith("/compact"):
            compact(sid)
            continue
        if text.startswith("Build the approved spec "):
            build(text, sid, mcp_config)
            continue
        voice = text.startswith("[Voice mode")
        said = text.split("\n\n", 1)[1] if "\n\n" in text else text
        said_first = said.split("\n")[0]
        match = next((r for k, r in replies.items() if k.lower() in said.lower()), None)
        if match is not None:
            reply_text(match, sid)
            result(sid, True, match)
        elif "permission" in said_first.lower():
            mcp = mcp or Mcp(mcp_config)
            answer = json.loads(mcp.tool("approve", {"tool_name": "Bash", "input": {"command": "ls"},
                                                     "tool_use_id": "toolu_x"}))
            if answer["behavior"] == "allow":
                tool_use("Bash", {"command": "ls"}, sid, "README.md")
                say = "Done, I ran the command."
            else:
                say = "Okay, I did not run it."
            reply_text(("<spoken>%s</spoken> Details follow." % say) if voice else say, sid)
            result(sid, True, say)
        elif said_first.startswith("tools "):
            state_ = {"mcp": mcp, "mode": mode}
            ran = run_tools(json.loads(said_first[6:]), sid, mcp_config, state_)
            mcp = state_["mcp"]
            say = "Ran: " + (", ".join(ran) or "nothing")
            reply_text(say, sid)
            result(sid, True, say)
        elif "share" in said_first.lower():
            mcp = mcp or Mcp(mcp_config)
            with open("report.txt", "w") as f:
                f.write("fake report\n")
            out = mcp.tool("share_file", {"path": "report.txt", "caption": "The report"})
            reply_text(out, sid)
            result(sid, True, out)
        elif "slow" in said_first.lower():
            emit({"type": "stream_event", "session_id": sid, "parent_tool_use_id": None,
                  "event": {"type": "content_block_start", "index": 0, "content_block": {"type": "text"}}})
            for i in range(int(float(os.environ.get("FAKE_CLAUDE_SLOW_SECONDS", "10")) * 10)):
                if interrupt.wait(0.1):
                    break
                emit({"type": "stream_event", "session_id": sid, "parent_tool_use_id": None,
                      "event": {"type": "content_block_delta", "index": 0,
                                "delta": {"type": "text_delta", "text": f"part{i} "}}})
            if interrupt.is_set():
                result(sid, False, "interrupted")
            else:
                reply_text("Done slowly.", sid)
                result(sid, True, "Done slowly.")
        elif "background" in said_first.lower() or "handback" in said_first.lower():
            say = "I started the tests in the background."
            reply_text(f"<spoken>{say}</spoken>" if voice else say, sid)
            start_background(sid, voice, handback="handback" in said_first.lower())
            result(sid, True, say)
        elif "fold" in said_first.lower():
            # Claude Code takes a message sent mid-turn into the running turn: one reply, one result for all.
            time.sleep(float(os.environ.get("FAKE_CLAUDE_FOLD_SECONDS", "1.5")))
            with cv:
                more = [m for m in queue if m is not None]
                queue[:] = [m for m in queue if m is None]
            says = [f"You said: {said_first}"]
            for m in more:
                log("folded", m)
                if m.get("uuid"):
                    taken.append(m["uuid"])
                t2 = user_text(m["message"]["content"])[0]
                says.append("Also: " + (t2.split("\n\n", 1)[1] if "\n\n" in t2 else t2).split("\n")[0])
            reply_text(" ".join(says), sid)
            result(sid, True, " ".join(says))
        elif "crash" in said_first.lower():
            emit({"type": "stream_event", "session_id": sid, "parent_tool_use_id": None,
                  "event": {"type": "content_block_start", "index": 0, "content_block": {"type": "text"}}})
            sys.stdout.flush()
            os._exit(3)
        else:
            extra = f" ({images} image{'s' if images != 1 else ''})" if images else ""
            say = f"You said: {said_first}{extra}"
            reply_text(f"<spoken>Yes, I can hear you.</spoken> {say}" if voice else say, sid)
            result(sid, True, say)


if __name__ == "__main__":
    sys.exit(main())
