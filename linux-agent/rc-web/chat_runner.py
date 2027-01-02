#!/usr/bin/env python3
"""One in-app chat: owns a headless Claude Code process (`claude -p`, stream-json in and out) for a folder.

The agent (server.py) starts one runner per chat, in its own systemd user scope, so a chat keeps going while the
agent restarts or updates. The runner:
  * appends everything the app shows to events.jsonl (one JSON object per line, numbered by `seq`), which the
    agent reads to answer long polls; history therefore survives the phone, the agent and the runner going away;
  * writes the reply being typed right now to partial.json (replaced, never appended);
  * takes commands on a unix socket (`sock`, mode 600) as one JSON line in, one JSON line out:
      send {id, text, voice, files}   react {seq, emoji}   interrupt   permission {id, allow}   mode {mode}
      stop   ping (answers with the agent version this runner's code is from, so the agent restarts an
      outdated runner once it's idle)
    and, from chat_mcp.py (the MCP server Claude starts): ask {tool, input}, share {path, caption};
  * starts Claude when a message arrives and resumes the same conversation (--resume) after Claude or the runner
    exited; exits by itself after CHAT_IDLE_SECONDS without work;
  * hands each message to Claude at once, even mid-turn: Claude Code may answer it within the running turn (barge-in),
    so one result can answer several messages; the result's user_message_uuids say which, and each gets a turn_end;
  * compacts the conversation (Claude Code's /compact) once it is past CHAT_COMPACT_TOKENS and the chat is idle:
    every turn re-reads the whole conversation, so a long chat gets slow to answer well before Claude Code would
    compact by itself (near the full context window).

Nothing from a request reaches a shell: Claude gets the message on stdin as JSON, and every process is started
with an argv list. The chat's permission mode is one of PERMISSION_MODES, chosen per chat in the app like the Claude
app's mode picker; anything that skips permission checks (bypassPermissions, dontAsk) is never set. Model and effort
are never set here: the user's Claude settings own them.

Usage: chat_runner.py CHAT_DIR      (CHAT_DIR holds meta.json, written by chat.py)
"""
import base64
import fcntl
import json
import mimetypes
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import assistant  # noqa: E402  (next to this file; -I keeps the script dir off sys.path)
import chat_helpers  # noqa: E402
import claude_env  # noqa: E402
import runs  # noqa: E402


def code_version(root=HERE.parent):
    """The agent version this code came with (VERSION next to rc-web/), read once at start: a runner keeps the code
    it started with after the agent updates, and the agent compares this with its own (chat.AGENT_VERSION)."""
    try:
        return (Path(root) / "VERSION").read_text().strip()[:32] or "dev"
    except OSError:
        return "dev"


RUNNER_VERSION = code_version()
IDLE_SECONDS = int(os.environ.get("CHAT_IDLE_SECONDS", "1200"))
INTERRUPT_GRACE = float(os.environ.get("CHAT_INTERRUPT_GRACE", "8"))
MAX_SHARE_BYTES = 200 * 1024 * 1024
MAX_REQUEST = 4 * 1024 * 1024        # one socket request line: a 100 000-character message, escaped, is up to 1.2 MB
MAX_INLINE_IMAGE = 3_750_000          # the API's per-image limit, before base64
INLINE_IMAGE_TYPES = {"image/png", "image/jpeg", "image/gif", "image/webp"}
PARTIAL_EVERY = 0.15
PREPROCESS_TIMEOUT = 600
CONNECT_TRIES = int(os.environ.get("CHAT_CONNECT_TRIES", "60"))  # seconds the Home chat's MCP servers may take

# Compact once the conversation Claude reads each turn is past this many tokens (0: never), after the chat has been
# quiet for COMPACT_IDLE_SECONDS, so a quick follow-up doesn't wait behind the summary. After a compaction (or a
# failed one) it must grow by half the threshold again first: the summary plus Claude's system prompt and tools can
# stay above a low threshold, which would otherwise compact after every turn.
COMPACT_TOKENS = int(os.environ.get("CHAT_COMPACT_TOKENS", "60000"))
# 90 s: a voice chat has gaps of 20-30 s between messages, and a compaction started in one makes the next turn wait.
COMPACT_IDLE_SECONDS = float(os.environ.get("CHAT_COMPACT_IDLE_SECONDS", "90"))
# Sent as a user message on its own (no mode line): Claude Code runs slash commands given over stream-json.
COMPACT_PROMPT = ("/compact Keep the decisions made, open branches and PRs and their state, the user's rules and "
                  "preferences, background work still running or queued, and what we were about to do next.")

# The modes a chat can be in, as the Claude app offers them: Manual (ask before changes), Accept edits, Plan, Auto
# (Claude decides). Never bypassPermissions or dontAsk: those skip the checks altogether.
PERMISSION_MODES = ("default", "acceptEdits", "plan", "auto")

# Every user message starts with one of these lines, so Claude follows the mode the user is in *now*: a chat can
# switch between speaking and typing at any message (the system prompt is fixed when Claude starts).
VOICE_LINE = ("[Voice mode: the user is driving and hears your reply through text-to-speech. Begin your reply with "
              "<spoken>one or two short sentences</spoken>, warm, polite and natural, as a kind person would say them "
              "(no flattery, no filler): no code, lists, file paths, URLs or markdown inside it. Put any details after </spoken>; they are shown on screen later, not read out. "
              "Ask before anything long or risky.]")
TYPED_LINE = "[Typed mode: the user is reading on a phone screen. Answer normally; don't use <spoken> tags.]"
# Helpers given a worktree outside the repository (a short path in the home folder, /tmp) lose the project's
# .claude settings, skills and plugins, and tools that look for files next to the checkout (graphify-out) find nothing.
WORKTREE_RULE = ("Git worktrees: create them only inside the repository you were started in, at "
                 "<repo>/.claude/worktrees/<short-name>, never anywhere else (not the home folder, not /tmp), even when "
                 "a tool complains that a path is too long: then tell the user instead of moving out. Keep "
                 ".claude/worktrees/ out of git status (add it to .git/info/exclude if git shows it). Give every helper "
                 "you start its worktree path and tell it to work only there. After creating a worktree, if the "
                 "repository has a graphify-out folder and the worktree doesn't, link it in: "
                 "ln -s <repo>/graphify-out <worktree>/graphify-out.")
SYSTEM_PROMPT = ("You are being used from the Benchyard phone app. When you create or change a file the user "
                 "should open on the phone (a report, image, log, archive), call the share_file tool with its path. "
                 "Each user message starts with a [Voice mode …] or [Typed mode …] line: follow the latest one. "
                 # The user talks to this chat from a phone, often driving: a turn that codes for minutes leaves them
                 # unanswered, and their next message waits behind it. Helpers do the work; this chat stays free.
                 "Stay available to talk: answer every message within seconds. Do quick questions and short lookups "
                 "yourself, but hand any task that needs more (coding, tests, builds, research, long reads) to a "
                 "background agent (the Agent tool with run_in_background), tell the user in a sentence what you "
                 "started, and end your turn. Don't wait for it or poll it: you are told when it finishes, and then "
                 "you give the user the result: say which earlier request it was about and what came out of it, warmly and "
                 "briefly, without opening with \"by the way\" (the app adds that). Run at most 5 background agents at once: when 5 are running, queue "
                 "further work, tell the user it is queued, and start it when one finishes. While helpers work, "
                 "answer new messages at once; when asked how things are going, check on them. "
                 "The user can react to your messages with an emoji. A message that is only a [Reaction] line is "
                 "the user's answer to the quoted message of yours: 👍 means yes / go ahead with what that message "
                 "asked or proposed, 👎 means no. It approves only that quoted message's question, nothing else and "
                 "nothing later. A [Reactions since your last turn: …] line lists other reactions as context; they "
                 "approve nothing. " + WORKTREE_RULE)

# Emoji reactions on Claude's messages (POST chat/react). 👍/👎 on Claude's latest message while it's idle answer it
# (a turn); every other reaction waits silently and is prepended to the user's next message as context.
REACTIONS = ("👍", "❤️", "✅", "😂", "🙏", "🚀", "👎")
ANSWER_REACTIONS = ("👍", "👎")
REACTION_QUOTE = 200          # characters of the reacted message quoted in an answer reaction
SILENT_QUOTE = 80             # ... and in the line of silent reactions


def quote(text, n):
    """The start of a message of Claude's, on one line, for a reaction to point at."""
    text = " ".join(re.sub(r"</?spoken>", " ", text or "").split())
    return text if len(text) <= n else text[:n - 1].rstrip() + "…"


def reaction_text(emoji, text):
    return f'[Reaction] {emoji} on your message: "{quote(text, REACTION_QUOTE)}"'


def silent_reactions_line(pending, snippets):
    """One context line for the reactions since Claude's last turn ({target seq: emoji}, in order)."""
    if not pending:
        return ""
    return "[Reactions since your last turn: " + ", ".join(
        f'{emoji} on "{quote(snippets.get(seq, ""), SILENT_QUOTE)}"' for seq, emoji in pending.items()) + "]"


def clean_env():
    # No API key, base URL or model override (they'd win over the user's login: see claude_env.py)...
    env = claude_env.scrubbed({**os.environ, "PATH": f"{Path.home()}/.local/bin:/usr/local/bin:/usr/bin:/bin"})
    for k in list(env):  # ...nor a parent Claude session's or the agent's own settings (CLAUDE_BIN, CLAUDE_RC_*)
        if k.startswith("CLAUDE"):
            env.pop(k)
    # A permission question waits for the phone, which can take a while; don't let Claude give up on it.
    env["MCP_TOOL_TIMEOUT"] = str(24 * 3600 * 1000)
    # system/session_state_changed "idle": the fallback that ends turns a Claude Code without user_message_uuids
    # folded together (see Runner.on_idle).
    env["CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS"] = "1"
    return env


def claude_bin():
    return os.environ.get("CLAUDE_BIN") or shutil.which("claude", path=clean_env()["PATH"]) or "claude"


def write_atomic(path, text):
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text)
    os.replace(tmp, path)


def tool_summary(name, inp):
    """One short line for a tool call: what the app shows collapsed."""
    if not isinstance(inp, dict):
        return name
    for key in ("command", "file_path", "path", "pattern", "url", "query", "description", "prompt"):
        v = inp.get(key)
        if isinstance(v, str) and v.strip():
            v = " ".join(v.split())
            return f"{name}: {v[:160]}"
    return name


SESSION_ID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
MAX_HISTORY_EVENTS = 1000
MAX_TRANSCRIPT_BYTES = 64 * 1024 * 1024


def transcript_file(folder, session):
    """Claude Code's record of a conversation (as chat.project_dir: non-alphanumerics of the path become "-")."""
    return (Path.home() / ".claude" / "projects" / re.sub(r"[^A-Za-z0-9]", "-", str(Path(folder).resolve()))
            / f"{session}.jsonl")


def _when(entry):
    try:
        return round(datetime.fromisoformat(str(entry.get("timestamp", "")).replace("Z", "+00:00")).timestamp(), 3)
    except ValueError:
        return None


def transcript_history(path, after=None):
    """The conversation so far as chat events, for a chat opened on a conversation that began elsewhere (Remote
    Control, a terminal): prompts, Claude's text and its tool steps from Claude Code's own record, main thread only.
    Every prompt's turn gets a `turn_end`, so the app's turn tracking (what speak mode answers) stays in step. Each
    event is marked `history`. With `after` (Unix time), only what was written later: the turns Remote Control had
    while the chat was away. At most MAX_HISTORY_EVENTS, the newest, cut at a prompt."""
    out, results = [], {}
    try:
        if path.stat().st_size > MAX_TRANSCRIPT_BYTES:
            return []
        lines = path.read_bytes().split(b"\n")
    except OSError:
        return []
    entries = []
    for line in lines:
        try:
            e = json.loads(line)
        except ValueError:
            continue
        if isinstance(e, dict) and e.get("type") in ("user", "assistant") and not e.get("isSidechain") \
                and not e.get("isMeta") and not e.get("isCompactSummary") and isinstance(e.get("message"), dict):
            entries.append(e)
            content = e["message"].get("content")
            for b in content if isinstance(content, list) else ():
                if isinstance(b, dict) and b.get("type") == "tool_result" and isinstance(b.get("tool_use_id"), str):
                    results[b["tool_use_id"]] = bool(b.get("is_error"))
    if after is not None:
        entries = [e for e in entries if (_when(e) or 0) > after]
    in_turn = False
    for e in entries:
        t = _when(e)
        stamp = {"t": t} if t is not None else {}
        content = e["message"].get("content")
        if e["type"] == "user":
            if isinstance(content, str):
                texts = [content]
            else:
                texts = [b.get("text", "") for b in content or () if isinstance(b, dict) and b.get("type") == "text"]
            text = "\n".join(x for x in texts if isinstance(x, str)).strip()
            voice = text.startswith("[Voice mode")
            if text.startswith(("[Voice mode", "[Typed mode")):
                text = text.split("\n", 1)[1].strip() if "\n" in text else ""
            if text.startswith("[Reactions since your last turn:"):
                text = text.split("\n", 1)[1].strip() if "\n" in text else ""
            if not text or text.startswith("<"):  # tool results, slash command output, reminders
                continue
            if in_turn:
                out.append({"type": "turn_end", "ok": True, "interrupted": False, "history": True, **stamp})
            out.append({"type": "user", "id": str(e.get("uuid") or uuid.uuid4().hex), "text": text, "voice": voice,
                        "files": [], "history": True, **stamp})
            in_turn = True
        else:
            for b in content if isinstance(content, list) else ():
                if not isinstance(b, dict):
                    continue
                if b.get("type") == "text" and isinstance(b.get("text"), str) and b["text"].strip():
                    out.append({"type": "assistant", "text": b["text"], "history": True, **stamp})
                elif b.get("type") == "tool_use" and isinstance(b.get("id"), str):
                    name = str(b.get("name") or "tool")
                    out.append({"type": "tool", "id": b["id"], "name": name,
                                "summary": tool_summary(name, b.get("input")), "history": True, **stamp})
                    out.append({"type": "tool_done", "id": b["id"], "error": results.get(b["id"], False),
                                "history": True, **stamp})
    if in_turn:
        out.append({"type": "turn_end", "ok": True, "interrupted": False, "history": True})
    if len(out) > MAX_HISTORY_EVENTS:
        out = out[-MAX_HISTORY_EVENTS:]
        first = next((i for i, x in enumerate(out) if x["type"] == "user"), len(out))
        out = out[first:]
    return out


class EventLog:
    """events.jsonl: append-only, one event per line, `seq` counting from 1."""

    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        self.seq = 0
        self.user_ids = set()
        self.has_content = False    # any prompt or reply yet (else a conversation that began elsewhere is loaded)
        self.last_t = 0.0
        # For reactions: the start of each of Claude's messages, the newest assistant/user seq, each message's
        # reaction now, and reactions Claude hasn't been told about yet (cleared by the next user message).
        self.snippets = {}
        self.last_assistant = 0
        self.last_user = 0
        self.reactions = {}
        self.silent = {}
        try:
            with open(path, "rb") as f:
                for line in f:
                    try:
                        e = json.loads(line)
                    except ValueError:
                        continue  # a torn last line from a crash: skipped, seq continues after the good ones
                    self.seq = max(self.seq, int(e.get("seq", 0)))
                    if e.get("type") == "user" and e.get("id"):
                        self.user_ids.add(e["id"])
                    self.has_content = self.has_content or e.get("type") in ("user", "assistant")
                    self.last_t = max(self.last_t, float(e.get("t") or 0))
                    self.note(e)
        except OSError:
            pass
        self.f = open(path, "ab")
        os.chmod(path, 0o600)

    def append(self, type_, **fields):
        with self.lock:
            self.seq += 1
            e = {"seq": self.seq, "t": round(time.time(), 3), "type": type_, **fields}
            self.has_content = self.has_content or type_ in ("user", "assistant")
            self.last_t = max(self.last_t, float(e["t"]))
            self.f.write((json.dumps(e, ensure_ascii=False) + "\n").encode())
            self.f.flush()
            os.fsync(self.f.fileno())
            if type_ == "user" and fields.get("id"):
                self.user_ids.add(fields["id"])
            self.note(e)
            return e

    def note(self, e):
        t, seq = e.get("type"), e.get("seq")
        if not isinstance(seq, int):
            return
        if t == "assistant":
            self.snippets[seq] = quote(str(e.get("text") or ""), REACTION_QUOTE)
            self.last_assistant = seq
        elif t == "user":
            self.last_user = seq
            self.silent.clear()
        elif t == "reaction" and isinstance(e.get("target"), int):
            target, emoji = e["target"], e.get("emoji")
            if emoji:
                self.reactions[target] = emoji
            else:
                self.reactions.pop(target, None)
            self.silent.pop(target, None)
            if emoji and not e.get("answer"):
                self.silent[target] = emoji


class Ask:
    def __init__(self, pid):
        self.id = pid
        self.done = threading.Event()
        self.allow = False
        self.message = ""


class Runner:
    home_mcp = None
    build = None

    def __init__(self, chat_dir):
        self.dir = Path(chat_dir)
        self.meta_path = self.dir / "meta.json"
        self.meta = json.loads(self.meta_path.read_text())
        self.folder = Path(self.meta["path"])
        self.log = EventLog(self.dir / "events.jsonl")
        self.load_history()
        self.partial_path = self.dir / "partial.json"
        self.partial_path.unlink(missing_ok=True)
        self.sock_path = self.dir / "sock"
        self.lock = threading.RLock()
        self.proc = None
        self.pending = 0            # messages accepted (queued here or handed to Claude) whose turn hasn't ended
        # Messages written to Claude and not answered yet: [uuid, time written]. Claude Code can fold a message sent
        # mid-turn into the running turn (useful: it's how the user barges in), so one result can answer several;
        # its user_message_uuids say which. Without them (older Claude Code), each result answers the oldest and
        # an idle signal ends the rest.
        self.inflight = []
        self.uuids_seen = False     # this Claude reports user_message_uuids on results
        self.last_result = 0.0
        self.interrupted = False
        self.background = 0         # background agents/commands Claude has running; they wake it when they finish
        # Helpers (chat_helpers.py): task id -> record, the Agent tool call each came from, a helper's messages that
        # came before its task_started, and when each last logged a `helper` event.
        self.helpers = self.load_helpers()
        self.helper_tools = {h["tool"]: h["id"] for h in self.helpers.values() if h.get("tool")}
        self.helper_early = {}
        self.helper_logged = {}
        for h in [h for h in self.helpers.values() if h["state"] == "running"]:
            self.end_helper(h, "stopped", "")  # a new runner: the Claude they ran in is gone
        self.asks = {}
        self.last_activity = time.time()
        self.queue = []
        self.queue_cv = threading.Condition(self.lock)
        self.stopping = False
        self.partial = {"text": "", "n": 0, "written": 0.0}
        self.mode_requests = {}     # control request id -> the mode asked of a running Claude
        self.restart_for_mode = False
        self.context = 0            # tokens Claude read in the last turn's last API call (the conversation's size)
        self.turn_context = 0       # ... of the last main-thread API call so far in this turn
        self.compacting = None      # while a compaction runs: {"before": tokens, "boundary": compact_metadata}
        self.compact_floor = 0      # context right after the last compaction (or failed try): it must grow first
        self.measure_floor = False  # the next turn's context is that floor
        self.compact_timer = None
        # The Home assistant (its own MCP connections) and quick questions (no tools) start Claude differently.
        self.quick = self.meta.get("folder") == assistant.QUICK_FOLDER
        self.home_mcp = assistant.HomeConnections(self.dir) if self.meta.get("folder") == assistant.HOME_FOLDER else None
        self.mcp_requests = set()
        # A build (runs.py): its own brief and rules, and a running token count.
        self.build = runs.TokenCount(self.dir) if self.meta.get("folder") == runs.chat.RUNS_FOLDER else None

    def load_history(self):
        """A chat on a conversation that began elsewhere shows it from the start, and one that comes back from Remote
        Control shows the turns it had there: what Claude's record holds that is newer than the chat's last event.
        (The runner holds the chat's lock, so nothing else writes events.jsonl.)"""
        sid = self.meta.get("sessionId")
        if not isinstance(sid, str) or not SESSION_ID.fullmatch(sid):
            return
        after = self.log.last_t if self.log.has_content else None
        for e in transcript_history(transcript_file(self.folder, sid), after):
            self.log.append(e.pop("type"), **e)

    # ------------------------------------------------------------------ meta

    def save_meta(self):
        write_atomic(self.meta_path, json.dumps(self.meta, indent=1))

    def mode(self):
        m = self.meta.get("permissionMode")
        return m if m in PERMISSION_MODES else "default"

    def apply_mode(self, mode, requested=None):
        """Records the mode Claude is in now; logs a `mode` event when it changed (with what was asked, if Claude
        is in another one, e.g. auto isn't available for this account and it started in default)."""
        if mode not in PERMISSION_MODES:
            return
        with self.lock:
            if mode == self.mode() and (requested is None or requested == mode):
                return
            self.meta["permissionMode"] = mode
            self.save_meta()
        fields = {"requested": requested} if requested and requested != mode else {}
        self.log.append("mode", mode=mode, **fields)

    # ------------------------------------------------------------------ Claude

    def mcp_config(self):
        return json.dumps({"mcpServers": {"claude_rc": {
            "command": sys.executable, "args": ["-I", str(HERE / "chat_mcp.py"), str(self.sock_path)]}}})

    def argv(self):
        a = [claude_bin(), "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose",
             "--include-partial-messages", "--permission-mode", self.mode()]
        if self.quick:
            a += assistant.quick_argv(self.dir)
        elif self.build:
            a += runs.claude_args(self.mcp_config())
        else:
            a += self.home_mcp.argv(self.mcp_config(), clean_env()) if self.home_mcp else \
                ["--mcp-config", self.mcp_config(), "--disallowedTools"]
            a += runs.guard()  # more values for --disallowedTools, which Home's arguments end with too
            a += ["--permission-prompt-tool", "mcp__claude_rc__approve",
                  "--allowedTools", "mcp__claude_rc__share_file",
                  "--append-system-prompt", SYSTEM_PROMPT + (assistant.home_prompt() if self.home_mcp else "")]
        sid = self.meta["sessionId"]
        a += ["--resume", sid] if self.meta.get("started") else ["--session-id", sid]
        return a

    def ensure_claude(self):
        with self.lock:
            if self.proc and self.proc.poll() is None:
                return
            # Home: Claude's and its MCP servers' stderr can quote connections.json, so it isn't kept.
            err = open(os.devnull if self.home_mcp else self.dir / "claude.stderr", "wb")
            self.proc = subprocess.Popen(self.argv(), cwd=self.folder, env=clean_env(), stdin=subprocess.PIPE,
                                         stdout=subprocess.PIPE, stderr=err, start_new_session=True)
            err.close()
            self.log.append("status", state="starting")
            threading.Thread(target=self.read_claude, args=(self.proc,), daemon=True).start()

    def write_claude(self, obj):
        with self.lock:
            p = self.proc
        try:
            p.stdin.write((json.dumps(obj) + "\n").encode())
            p.stdin.flush()
            return True
        except (OSError, AttributeError, ValueError):
            return False

    def read_claude(self, proc):
        for line in proc.stdout:
            try:
                msg = json.loads(line)
            except ValueError:
                continue
            try:
                self.on_claude(msg)
            except Exception as e:  # one odd message must not stop the chat
                print(f"chat_runner: skipped a message: {e!r}", file=sys.stderr)
        proc.wait()
        self.on_claude_exit(proc)

    def on_claude(self, msg):
        t = msg.get("type")
        if self.build:
            self.build.see(msg)
        if t == "system" and msg.get("subtype") == "init":
            with self.lock:
                if not self.meta.get("started"):
                    self.meta["started"] = True
                    self.save_meta()
                asked = self.mode()
            self.apply_mode(msg.get("permissionMode"), requested=asked)
            if self.home_mcp and self.home_mcp.servers and "mcp_servers" in msg:
                starting = self.home_mcp.starting()
                self.home_mcp.report(msg["mcp_servers"])
                if starting:  # the first init of this Claude: ask for errors, and for servers still connecting
                    threading.Thread(target=self.watch_connections, args=(self.proc,), daemon=True).start()
            return
        if t == "system" and msg.get("subtype") == "status" and msg.get("permissionMode"):
            self.apply_mode(msg["permissionMode"])  # changed by us, or by Claude (leaving plan mode)
            return
        if t == "system" and msg.get("subtype") in ("task_started", "task_progress", "task_notification"):
            self.on_helper(msg)
            return
        if t == "system" and msg.get("subtype") == "background_tasks_changed":
            tasks = [x for x in msg.get("tasks") or [] if isinstance(x, dict)]
            with self.lock:
                changed = len(tasks) != self.background
                self.background = len(tasks)
                self.last_activity = time.time()
            for x in tasks:  # one whose task_started we missed (Claude Code older than task messages)
                if isinstance(x.get("task_id"), str) and chat_helpers.HELPER_ID.fullmatch(x["task_id"]) \
                        and x["task_id"] not in self.helpers:
                    self.on_helper({"subtype": "task_started", **x})
            if changed:
                self.log.append("background", count=len(tasks),
                                tasks=[str(x.get("description") or "")[:120] for x in tasks if not x.get("parent_task_id")])
            return
        if t == "control_response":
            self.on_control_response(msg.get("response") or {})
            return
        if t == "system" and msg.get("subtype") == "compact_boundary":
            with self.lock:
                if self.compacting is not None:
                    self.compacting["boundary"] = msg.get("compact_metadata") or {}
            return
        if msg.get("parent_tool_use_id"):
            self.on_helper_message(msg)  # a helper's own messages: its log, never the chat
            return
        if t == "stream_event":
            ev = msg.get("event") or {}
            if ev.get("type") == "content_block_start" and (ev.get("content_block") or {}).get("type") == "text":
                self.set_partial("", new=True)
            elif ev.get("type") == "content_block_delta" and (ev.get("delta") or {}).get("type") == "text_delta":
                self.set_partial(self.partial["text"] + ev["delta"].get("text", ""))
            return
        if t == "assistant":
            used = context_tokens((msg.get("message") or {}).get("usage"))
            if used:
                self.turn_context = used
            for block in (msg.get("message") or {}).get("content") or []:
                if block.get("type") == "text" and block.get("text", "").strip():
                    self.clear_partial()
                    self.log.append("assistant", text=block["text"])
                elif block.get("type") == "tool_use":
                    name = block.get("name", "tool")
                    if name.startswith("mcp__claude_rc__"):
                        continue  # our own share/approve tools show as their own events
                    self.log.append("tool", id=block.get("id"), name=name,
                                    summary=tool_summary(name, block.get("input")))
            return
        if t == "user":
            content = (msg.get("message") or {}).get("content")
            if isinstance(content, list):
                for block in content:
                    if block.get("type") == "tool_result":
                        self.log.append("tool_done", id=block.get("tool_use_id"), error=bool(block.get("is_error")))
            return
        if t == "system" and msg.get("subtype") == "session_state_changed":
            if msg.get("state") == "idle":
                self.on_idle()
            return
        if t == "result":
            self.on_result(msg)

    def on_result(self, msg):
        self.clear_partial()
        origin = msg.get("origin")
        kind = origin.get("kind") if isinstance(origin, dict) else None
        listed = msg.get("user_message_uuids")
        listed = {u for u in listed if isinstance(u, str)} if isinstance(listed, list) else None
        # A turn our stdin didn't start: a background task finished (task-notification), a subagent handed back
        # its report (peer), a coordinator... Messages we write carry no origin; a person's typing is "human".
        by_itself = kind not in (None, "human")
        with self.lock:
            # Messages wait in the runner while a compaction runs, so a result now is the compaction's (or a turn
            # Claude started by itself).
            compacted = self.compacting if not by_itself else None
            if compacted is not None:
                self.compaction_over()
                self.last_activity = time.time()
        if compacted is not None:
            self.on_compacted(compacted, msg)
            return
        used = result_context(msg.get("usage")) or self.turn_context
        with self.lock:
            self.turn_context = 0
            self.last_result = time.time()
            if used:
                self.context = used
                if self.measure_floor:
                    self.compact_floor, self.measure_floor = used, False
            if listed is not None:
                self.uuids_seen = True
                before = len(self.inflight)
                self.inflight = [x for x in self.inflight if x[0] not in listed]
                answered = before - len(self.inflight)
            elif by_itself or not self.inflight:
                answered = 0
            else:
                self.inflight.pop(0)
                answered = 1
            # Answering none of our messages (by its origin, or by the messages it lists) is a woke turn. One that
            # took in a message of ours answers it, whoever started it.
            woke = answered == 0 and (by_itself or listed is not None)
            interrupted = self.interrupted and not woke
            if interrupted:
                # Stop drops everything still waiting too (cancel_queued): no other result will answer it.
                answered, self.inflight = self.pending, []
            self.pending = max(0, self.pending - answered)
            if self.pending == 0:
                self.interrupted = False
            self.last_activity = time.time()
        ok = not msg.get("is_error") and msg.get("subtype") == "success"
        fields = {"ok": ok and not interrupted, "interrupted": interrupted}
        if woke:
            fields["woke"] = True
        if not ok and not interrupted:
            fields["error"] = str(msg.get("result") or msg.get("subtype") or "error")[:500]
        self.end_turns(max(1, answered), **fields)
        self.restart_if_idle()
        self.schedule_compact()

    def end_turns(self, n, **fields):
        """One turn_end per message a turn closed, as the app counts them: the turn's own, then a `folded` one for
        each other message it took in (or dropped, when stopped), which has no reply of its own."""
        self.log.append("turn_end", **fields)
        for _ in range(n - 1):
            self.log.append("turn_end", ok=True, interrupted=False, folded=True)

    def on_idle(self):
        """Claude has nothing left to do: every message written before its last result was answered by it, folded
        in. Only for a Claude Code without user_message_uuids (those count exactly); messages written since the
        last result may still be on their way in, so they stay open. (Claude Code says idle only once background
        agents are done too, so this can come late; it's the fallback.)"""
        with self.lock:
            if self.uuids_seen or self.compacting is not None:
                return
            stale = [x for x in self.inflight if x[1] <= self.last_result]
            if not stale:
                return
            self.inflight = [x for x in self.inflight if x[1] > self.last_result]
            self.pending = max(0, self.pending - len(stale))
            if self.pending == 0:
                self.interrupted = False
        for _ in stale:
            self.log.append("turn_end", ok=True, interrupted=False, folded=True)
        self.restart_if_idle()
        self.schedule_compact()

    def compaction_over(self):
        """Call with self.lock held: messages held back while compacting go to Claude now."""
        self.compacting = None
        self.queue_cv.notify_all()

    # ------------------------------------------------------------------ compaction

    def compact_due(self):
        """Past the threshold, grown since the last compaction, and nothing going on that a compaction would hold
        up or (by restarting Claude, should it come to that) kill. Call with self.lock held."""
        return (COMPACT_TOKENS > 0 and not self.build and self.context > COMPACT_TOKENS
                and self.context - self.compact_floor >= COMPACT_TOKENS // 2
                and self.compacting is None and not self.stopping and not self.restart_for_mode
                and self.pending == 0 and not self.queue and not self.asks and not self.background
                and bool(self.proc and self.proc.poll() is None))

    def schedule_compact(self):
        with self.lock:
            if not self.compact_due():
                return
            if self.compact_timer:
                self.compact_timer.cancel()
            self.compact_timer = threading.Timer(COMPACT_IDLE_SECONDS, self.maybe_compact)
            self.compact_timer.daemon = True
            self.compact_timer.start()

    def maybe_compact(self):
        with self.lock:
            # Anything since the timer was set (a message, a reaction, a permission answer) puts it off.
            if not self.compact_due() or time.time() - self.last_activity < COMPACT_IDLE_SECONDS - 0.05:
                return
            before = self.context
            self.compacting = {"before": before, "boundary": None}
            self.last_activity = time.time()
        self.log.append("compact", state="running", before=before)
        if not self.write_claude({"type": "user", "session_id": "", "parent_tool_use_id": None,
                                  "message": {"role": "user", "content": [{"type": "text", "text": COMPACT_PROMPT}]}}):
            with self.lock:
                failed = self.compacting
                self.compaction_over()
            if failed is not None:
                self.compact_failed(failed, "Couldn't reach Claude.")

    def on_compacted(self, compacted, msg):
        """The compaction's own result: it answers no message, so no turn_end (the app's turn tracking and speak
        mode never see it); only a `compact` event. Claude Code reports a compaction that worked with a
        compact_boundary (tokens before and after) ahead of its result."""
        meta = compacted.get("boundary")
        ok = meta is not None and not msg.get("is_error")
        if not ok:
            self.compact_failed(compacted, str(msg.get("result") or msg.get("subtype") or "no summary")[:300])
        else:
            before = _int(meta.get("pre_tokens")) or compacted["before"]
            after = _int(meta.get("post_tokens"))
            with self.lock:
                self.context = after or 0
                self.compact_floor, self.measure_floor = 0, True
            self.log.append("compact", state="done", before=before, after=after)
        self.restart_if_idle()

    def compact_failed(self, compacted, error):
        with self.lock:
            self.compact_floor, self.measure_floor = self.context, False  # retry only after it grows again
        self.log.append("compact", state="failed", before=compacted["before"], error=error)

    def watch_connections(self, proc):
        """Asks Claude how its MCP servers did until none is still connecting (a control request: no tokens)."""
        for _ in range(CONNECT_TRIES):
            with self.lock:
                if proc is None or self.proc is not proc or proc.poll() is not None:
                    return
                rid = uuid.uuid4().hex
                self.mcp_requests.add(rid)
            if not self.write_claude({"type": "control_request", "request_id": rid,
                                      "request": {"subtype": "mcp_status"}}):
                return
            time.sleep(1)
            if not self.home_mcp.starting():
                return
        self.home_mcp.give_up("It took too long to start.")

    def refresh_connections(self):
        """connections.json changed while Claude is up: end an idle Claude, so this message starts one with the new
        connections (same conversation). With anything going on, it waits for a later message."""
        with self.lock:
            proc = self.proc
            if not (self.home_mcp and proc and proc.poll() is None and self.home_mcp.changed()) or self.inflight \
                    or self.asks or self.background or self.turn_context or self.partial["text"]:
                return
            self.proc = None
        terminate(proc)

    def on_control_response(self, r):
        with self.lock:
            if r.get("request_id") in self.mcp_requests:
                self.mcp_requests.discard(r["request_id"])
                if r.get("subtype") == "success":
                    self.home_mcp.report((r.get("response") or {}).get("mcpServers"))
                return
            mode = self.mode_requests.pop(r.get("request_id"), None)
        if mode is None:
            return
        if r.get("subtype") == "success":
            self.apply_mode((r.get("response") or {}).get("mode") or mode)
            return
        # A Claude Code that can't change the mode while it runs: restart it in the new mode once it's idle; the
        # next message resumes the same conversation. The mode event goes out only after an idle Claude has exited,
        # so a message sent once the app shows the new mode starts a new Claude instead of reaching the old one.
        with self.lock:
            changed = mode != self.mode()
            self.meta["permissionMode"] = mode
            self.save_meta()
            self.restart_for_mode = True
        self.restart_if_idle()
        if changed:
            self.log.append("mode", mode=mode)

    def restart_if_idle(self):
        with self.lock:
            if not self.restart_for_mode or self.pending or self.asks or self.background or self.compacting:
                return
            self.restart_for_mode = False
            proc = self.proc
        if proc and proc.poll() is None:
            terminate(proc)

    def set_mode(self, req):
        mode = req.get("mode")
        if mode not in PERMISSION_MODES:
            return {"ok": False, "code": "bad_mode", "error": "mode: one of " + ", ".join(PERMISSION_MODES)}
        with self.lock:
            running = bool(self.proc and self.proc.poll() is None)
            rid = uuid.uuid4().hex
            if running:
                self.mode_requests[rid] = mode
        if running and self.write_claude({"type": "control_request", "request_id": rid,
                                          "request": {"subtype": "set_permission_mode", "mode": mode}}):
            return {"ok": True, "mode": mode}
        with self.lock:
            self.mode_requests.pop(rid, None)
        self.apply_mode(mode)  # Claude isn't running: it starts in this mode with the next message
        return {"ok": True, "mode": mode}

    def on_claude_exit(self, proc):
        self.clear_partial()
        with self.lock:
            if self.proc is not proc:
                return
            self.proc = None
            if self.home_mcp:
                self.home_mcp.cleanup()
                self.home_mcp.give_up("Claude stopped before it had started.")
            pending, interrupted = self.pending - len(self.queue), self.interrupted
            self.pending = len(self.queue)  # not handed to Claude yet: the next Claude gets them
            self.inflight = []
            self.interrupted = False
            self.last_activity = time.time()
            compacting = self.compacting
            self.compaction_over()
            self.turn_context = 0
            gone = [h for h in self.helpers.values() if h["state"] == "running"]
        for h in gone:  # helpers run inside Claude's process: they ended with it
            self.end_helper(h, "stopped", "")
        self.deny_all("Claude stopped.")
        if compacting is not None:
            self.compact_failed(compacting, "Claude stopped.")
        if pending > 0:
            if interrupted:
                self.end_turns(pending, ok=False, interrupted=True)
            else:
                try:
                    tail = "" if self.home_mcp else (self.dir / "claude.stderr").read_text(errors="replace").strip()[-400:]
                except OSError:
                    tail = ""
                self.end_turns(pending, ok=False, interrupted=False,
                               error=f"Claude stopped unexpectedly (exit {proc.returncode}). {tail}".strip())
        if not self.stopping:
            self.log.append("status", state="idle")

    # ------------------------------------------------------------------ helpers (chat_helpers.py)

    def load_helpers(self):
        try:
            data = json.loads((self.dir / "helpers.json").read_text())
        except (OSError, ValueError):
            return {}
        out = {}
        for h in data.get("helpers") or [] if isinstance(data, dict) else []:
            if isinstance(h, dict) and isinstance(h.get("id"), str) and chat_helpers.HELPER_ID.fullmatch(h["id"]) \
                    and h.get("state") in chat_helpers.STATES:
                out[h["id"]] = {**chat_helpers.new(h["id"], None, None, ""), **chat_helpers.public(h)}
        return out

    def save_helpers(self):
        """helpers.json, which GET chat/helper reads: every running helper and the newest finished ones."""
        with self.lock:
            done = sorted((h for h in self.helpers.values() if h["state"] != "running"),
                          key=lambda h: h.get("ended") or 0)
            for h in done[:-chat_helpers.KEEP] if len(done) > chat_helpers.KEEP else []:
                self.helpers.pop(h["id"], None)
                self.helper_logged.pop(h["id"], None)
            rows = [chat_helpers.public(h) for h in self.helpers.values()]
            self.helper_tools = {h["tool"]: h["id"] for h in self.helpers.values() if h.get("tool")}
            try:
                write_atomic(self.dir / "helpers.json", json.dumps({"helpers": rows}))
            except OSError:
                pass

    def log_helper(self, h, force=False):
        now = time.time()
        with self.lock:
            if not force and now - self.helper_logged.get(h["id"], 0) < chat_helpers.STEP_EVERY:
                h["unlogged"] = True
                return
            self.helper_logged[h["id"]] = now
            h.pop("unlogged", None)
            row = chat_helpers.public(h)
        self.save_helpers()
        self.log.append("helper", **row)

    def on_helper(self, msg):
        tid = msg.get("task_id")
        if not (isinstance(tid, str) and chat_helpers.HELPER_ID.fullmatch(tid)):
            return
        sub = msg.get("subtype")
        with self.lock:
            h = self.helpers.get(tid)
            if h is None:
                h = chat_helpers.new(tid, msg.get("tool_use_id"), msg.get("task_type"), msg.get("description"))
                self.helpers[tid] = h
                started = True
            else:
                started = False
                if not h.get("tool") and isinstance(msg.get("tool_use_id"), str):
                    h["tool"] = msg["tool_use_id"]
            if h.get("tool"):
                self.helper_tools[h["tool"]] = tid
            early = self.helper_early.pop(h.get("tool"), []) if h.get("tool") else []
            self.last_activity = time.time()
        for m in early:
            self.write_helper_message(h, m)
        if sub == "task_notification":
            status = msg.get("status") if msg.get("status") in ("completed", "failed", "stopped") else "completed"
            self.end_helper(h, status, msg.get("summary"))
            return
        if sub == "task_progress":
            usage = msg.get("usage") if isinstance(msg.get("usage"), dict) else {}
            with self.lock:
                if isinstance(usage.get("tool_uses"), int):
                    h["tools"] = max(h["tools"], usage["tool_uses"])
                step = msg.get("summary") or msg.get("last_tool_name")
                if step and not h.get("streamed"):  # a helper's own tool lines say more than a tool's name
                    h["step"] = chat_helpers.clip(step, chat_helpers.STEP_CHARS)
        self.log_helper(h, force=started)

    def end_helper(self, h, state, summary):
        with self.lock:
            if h["state"] != "running":
                return
            h["state"], h["ended"] = state, round(time.time(), 3)
            h["summary"] = chat_helpers.clip(summary, chat_helpers.SUMMARY_CHARS)
        self.log_helper(h, force=True)

    def on_helper_message(self, msg):
        m = chat_helpers.slim(msg)
        if m is None:
            return
        with self.lock:
            tid = self.helper_tools.get(msg.get("parent_tool_use_id"))
            h = self.helpers.get(tid) if tid else None
            if h is None:  # before its task_started: kept until then (a few, in memory)
                early = self.helper_early.setdefault(str(msg.get("parent_tool_use_id")), [])
                if len(early) < 50 and len(self.helper_early) < 20:
                    early.append(m)
                return
        self.write_helper_message(h, m)
        steps = [b for b in m["message"]["content"] if b["type"] == "tool_use"]
        if steps and h["state"] == "running":
            with self.lock:
                h["streamed"] = True
                h["step"] = chat_helpers.clip(tool_summary(steps[-1]["name"], steps[-1]["input"]),
                                              chat_helpers.STEP_CHARS)
                h["tools"] += len(steps)
            self.log_helper(h)

    def write_helper_message(self, h, m):
        d = self.dir / "helpers"
        try:
            d.mkdir(mode=0o700, exist_ok=True)
            p = d / f"{h['id']}.jsonl"
            if p.exists() and p.stat().st_size > chat_helpers.MAX_LOG_BYTES:
                return
            with open(p, "a", encoding="utf-8") as f:
                f.write(json.dumps(m, ensure_ascii=False) + "\n")
            os.chmod(p, 0o600)
        except OSError:
            pass

    def flush_helper_steps(self):
        """A step held back by STEP_EVERY is logged once the interval is over (from idle_watch)."""
        with self.lock:
            due = [h for h in self.helpers.values() if h.get("unlogged")
                   and time.time() - self.helper_logged.get(h["id"], 0) >= chat_helpers.STEP_EVERY]
        for h in due:
            self.log_helper(h)

    # ------------------------------------------------------------------ partial reply

    def set_partial(self, text, new=False):
        p = self.partial
        if new:
            p["n"] += 1
        p["text"] = text
        now = time.time()
        if new or now - p["written"] >= PARTIAL_EVERY:
            p["written"] = now
            write_atomic(self.partial_path, json.dumps({"n": p["n"], "text": text}, ensure_ascii=False))

    def clear_partial(self):
        self.partial["text"] = ""
        self.partial_path.unlink(missing_ok=True)

    # ------------------------------------------------------------------ messages

    def send(self, req):
        mid, text = req.get("id"), req.get("text")
        files = req.get("files") or []
        with self.lock:
            if mid in self.log.user_ids:
                return {"ok": True, "duplicate": True}
            if self.stopping:
                return {"ok": False, "code": "stopping", "error": "the chat is stopping"}
            e = self.queue_message(mid, text, bool(req.get("voice")), files)
            if not self.meta.get("title") and text.strip():
                self.meta["title"] = " ".join(text.split())[:60]
                self.save_meta()
        return {"ok": True, "seq": e["seq"]}

    def queue_message(self, mid, text, voice, files, **extra):
        """Logs a user message and queues it for Claude, with the reactions Claude hasn't heard about yet (logging
        it clears them). Call with self.lock held."""
        note = silent_reactions_line(self.log.silent, self.log.snippets)
        e = self.log.append("user", id=mid, text=text, voice=voice, files=files, **extra)
        self.queue.append((text, voice, files, note))
        self.pending += 1
        self.last_activity = time.time()
        self.queue_cv.notify()
        return e

    def react(self, req):
        """An emoji on one of Claude's messages (or none: removed). 👍/👎 on Claude's latest message, with no turn
        running and nothing said since, answers it at once as a user message; anything else is told to Claude with
        the next message. A reaction only ever points at the message it is on, so a 👍 on an older message never
        approves anything newer."""
        target, emoji = req.get("seq"), req.get("emoji")
        if emoji is not None and emoji not in REACTIONS:
            return {"ok": False, "code": "bad_request", "error": "emoji: one of " + " ".join(REACTIONS) + " or null"}
        with self.lock:
            if not isinstance(target, int) or isinstance(target, bool) or target not in self.log.snippets:
                return {"ok": False, "code": "unknown_message", "error": "seq isn't one of Claude's messages here"}
            if self.stopping:
                return {"ok": False, "code": "stopping", "error": "the chat is stopping"}
            if self.log.reactions.get(target) == emoji:
                return {"ok": True, "answer": False, "unchanged": True}
            answer = (emoji in ANSWER_REACTIONS and target == self.log.last_assistant
                      and target > self.log.last_user and self.pending == 0 and not self.queue and not self.asks)
            e = self.log.append("reaction", target=target, emoji=emoji, answer=answer)
            out = {"ok": True, "seq": e["seq"], "answer": answer}
            if answer:
                u = self.queue_message("reaction-" + uuid.uuid4().hex[:16],
                                       reaction_text(emoji, self.log.snippets[target]), False, [],
                                       reaction=True, emoji=emoji, target=target)
                out["userSeq"] = u["seq"]
        return out

    def worker(self):
        """Hands each message to Claude as it comes, even mid-turn (Claude Code folds it into the running turn, so
        the user can barge in), except while a compaction runs: then it waits, so the compaction's result can't
        be mistaken for its answer, and goes right after."""
        while True:
            with self.lock:
                while not self.queue or self.compacting is not None:
                    self.queue_cv.wait()
                text, voice, files, note = self.queue.pop(0)
            content = self.build_content(text, voice, files, note)
            self.refresh_connections()
            self.ensure_claude()
            mid = str(uuid.uuid4())  # Claude lists it in user_message_uuids of the result that answers it
            with self.lock:
                self.inflight.append([mid, time.time()])
            ok = self.write_claude({"type": "user", "uuid": mid, "session_id": "", "parent_tool_use_id": None,
                                    "message": {"role": "user", "content": content}})
            if not ok:
                with self.lock:
                    self.inflight = [x for x in self.inflight if x[0] != mid]
                    self.pending = max(0, self.pending - 1)
                self.log.append("turn_end", ok=False, interrupted=False, error="Couldn't hand the message to Claude.")

    def build_content(self, text, voice, files, note=""):
        if self.build:
            return [{"type": "text", "text": text}]
        lines = [VOICE_LINE if voice else TYPED_LINE, "", *([note, ""] if note else []), text]
        blocks = []
        notes = []
        for f in files:
            path = self.dir / "files" / f["fileId"] / f["name"]
            if not path.is_file():
                continue
            mime = f.get("mime") or "application/octet-stream"
            size = path.stat().st_size
            notes.append(f"- {path} ({mime}, {size} bytes)")
            if mime in INLINE_IMAGE_TYPES and size <= MAX_INLINE_IMAGE:
                blocks.append({"type": "image", "source": {"type": "base64", "media_type": mime,
                                                             "data": base64.b64encode(path.read_bytes()).decode()}})
            elif mime.startswith(("audio/", "video/")):
                notes += [f"  {n}" for n in preprocess_media(path, mime)]
        if notes:
            lines += ["", "The user attached these files; they are saved on this PC. Open or process them with your "
                          "tools (as you would a file dropped into the Claude Code CLI):", *notes]
        return [{"type": "text", "text": "\n".join(lines)}, *blocks]

    # ------------------------------------------------------------------ interrupt, permissions, files

    def interrupt(self):
        """Stops the current turn and drops the messages waiting behind it. Background agents and commands keep
        running (spare_background_tasks): Stop is for the turn, and the user hears their results later."""
        with self.lock:
            if self.pending == 0:
                return {"ok": True, "busy": False}
            running = bool(self.proc and self.proc.poll() is None)
            if not self.inflight or not running:
                # Nothing at Claude (held back behind a compaction, say): dropping them here is the whole stop.
                n, self.pending, self.inflight = self.pending, 0, []
                self.queue.clear()
                self.interrupted = False
                closed = True
            else:
                self.interrupted = True
                self.queue.clear()
                proc = self.proc
                closed = False
        if closed:
            self.end_turns(n, ok=False, interrupted=True)
            return {"ok": True, "busy": False}
        self.deny_all("The user stopped this from the phone.")
        self.write_claude({"type": "control_request", "request_id": uuid.uuid4().hex,
                           "request": {"subtype": "interrupt", "cancel_queued": True,
                                       "spare_background_tasks": True}})
        threading.Thread(target=self.unless_stopped, args=(proc,), daemon=True).start()
        return {"ok": True, "busy": True}

    def unless_stopped(self, proc):
        """An interrupt Claude doesn't act on: end the process (the next message resumes the conversation), unless
        background work is running, which would die with it. Then the turn is given up here and Claude keeps
        going for its helpers."""
        time.sleep(INTERRUPT_GRACE)
        with self.lock:
            if not (self.proc is proc and self.pending > 0 and self.interrupted):
                return
            if not self.background:
                kill = True
            else:
                kill = False
                n, self.pending, self.inflight = self.pending, 0, []
                self.interrupted = False
                self.last_activity = time.time()
        if kill:
            terminate(proc)
        else:
            self.end_turns(n, ok=False, interrupted=True)

    def ask(self, req, conn):
        tool = str(req.get("tool") or "tool")
        inp = req.get("input") if isinstance(req.get("input"), dict) else {}
        a = Ask(uuid.uuid4().hex[:16])
        with self.lock:
            self.asks[a.id] = a
        detail = json.dumps(inp, ensure_ascii=False)
        self.log.append("permission", id=a.id, tool=tool, summary=tool_summary(tool, inp),
                        detail=detail[:2000])
        a.done.wait()
        with self.lock:
            self.asks.pop(a.id, None)
            self.last_activity = time.time()
        return {"ok": True, "allow": a.allow, "message": a.message}

    def answer(self, req):
        pid, allow = req.get("id"), req.get("allow")
        with self.lock:
            a = self.asks.get(pid)
            if not a or a.done.is_set():
                return {"ok": False, "code": "already_answered", "error": "already answered or gone"}
            a.allow = bool(allow)
            a.message = "" if a.allow else "The user denied this from the phone."
            a.done.set()
        self.log.append("permission_answer", id=pid, allow=bool(allow))
        return {"ok": True}

    def deny_all(self, message):
        with self.lock:
            asks = [a for a in self.asks.values() if not a.done.is_set()]
            for a in asks:
                a.allow, a.message = False, message
                a.done.set()
        for a in asks:
            self.log.append("permission_answer", id=a.id, allow=False, auto=True)

    def share(self, req):
        try:
            src = Path(str(req.get("path") or "")).expanduser()
            if not src.is_absolute():
                src = self.folder / src
            src = src.resolve()
            if self.home_mcp and self.home_mcp.hidden(src):
                return {"ok": False, "error": "that file holds secrets and can't be shared"}
            if not src.is_file():
                return {"ok": False, "error": f"not a file: {src}"}
            size = src.stat().st_size
            if size > MAX_SHARE_BYTES:
                return {"ok": False, "error": f"too big to share ({size} bytes; at most {MAX_SHARE_BYTES})"}
            fid = uuid.uuid4().hex
            name = safe_name(src.name)
            dest = self.dir / "files" / fid
            dest.mkdir(parents=True)
            shutil.copyfile(src, dest / name)
        except OSError as e:
            return {"ok": False, "error": str(e)}
        mime = mimetypes.guess_type(name)[0] or "application/octet-stream"
        caption = str(req.get("caption") or "")[:300]
        self.log.append("file", fileId=fid, name=name, size=size, mime=mime, caption=caption, source=str(src))
        return {"ok": True, "fileId": fid, "name": name}

    # ------------------------------------------------------------------ socket

    def handle(self, conn):
        with conn:
            conn.settimeout(30)
            try:
                buf = b""
                while not buf.endswith(b"\n"):
                    chunk = conn.recv(65536)
                    if not chunk:
                        return
                    buf += chunk
                    if len(buf) > MAX_REQUEST:
                        return
                req = json.loads(buf)
                conn.settimeout(None)
                resp = self.dispatch(req, conn)
            except (OSError, ValueError) as e:
                resp = {"ok": False, "error": str(e)}
            try:
                conn.sendall((json.dumps(resp) + "\n").encode())
            except OSError:
                pass

    def dispatch(self, req, conn):
        op = req.get("op")
        if op == "ping":
            with self.lock:
                return {"ok": True, "busy": self.pending > 0 or self.compacting is not None,
                        "claude": bool(self.proc and self.proc.poll() is None),
                        "asks": len(self.asks), "pid": os.getpid(), "version": RUNNER_VERSION,
                        "helpers": sum(1 for h in self.helpers.values()
                                       if h["state"] == "running" and h["kind"] == "agent"),
                        "queued": len(self.queue), "background": self.background}
        if op == "send":
            return self.send(req)
        if op == "react":
            return self.react(req)
        if op == "interrupt":
            return self.interrupt()
        if op == "permission":
            return self.answer(req)
        if op == "mode":
            return self.set_mode(req)
        if op == "ask":
            return self.ask(req, conn)
        if op == "share":
            return self.share(req)
        if op == "stop":
            threading.Thread(target=self.stop, daemon=True).start()
            return {"ok": True}
        return {"ok": False, "code": "unknown_op", "error": "unknown op"}

    def stop(self, reason="stopped"):
        with self.lock:
            if self.stopping:
                return
            self.stopping = True
            proc = self.proc
        self.deny_all("The chat was stopped.")
        if proc:
            terminate(proc)
            proc.wait()
        if self.home_mcp:
            self.home_mcp.cleanup()
        self.log.append("status", state=reason)
        self.sock_path.unlink(missing_ok=True)
        os._exit(0)

    def idle_watch(self):
        while True:
            time.sleep(min(5, max(1, IDLE_SECONDS / 4)))
            self.flush_helper_steps()
            with self.lock:
                # Background work would die with Claude, and its result with it.
                idle = (self.pending == 0 and not self.asks and not self.queue and not self.background
                        and self.compacting is None and time.time() - self.last_activity > IDLE_SECONDS)
            if idle:
                self.stop("asleep")

    def note_update(self):
        """The agent restarted this chat on its new code (chat.restart_runner left a note): say so in the log."""
        note = self.dir / "updated"
        try:
            old = json.loads(note.read_text()).get("from")
        except (OSError, ValueError, AttributeError):
            return
        note.unlink(missing_ok=True)
        self.log.append("status", state="updated", version=RUNNER_VERSION, **({"from": str(old)[:32]} if old else {}))

    def serve(self):
        self.sock_path.unlink(missing_ok=True)
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        old = os.umask(0o177)
        try:
            srv.bind(str(self.sock_path))
        finally:
            os.umask(old)
        srv.listen(16)
        threading.Thread(target=self.worker, daemon=True).start()
        threading.Thread(target=self.idle_watch, daemon=True).start()
        self.log.append("status", state="ready")
        self.note_update()
        while True:
            conn, _ = srv.accept()
            threading.Thread(target=self.handle, args=(conn,), daemon=True).start()


def _int(v):
    return v if isinstance(v, int) and not isinstance(v, bool) and v > 0 else 0


def context_tokens(usage):
    """What one API call read: new input plus cached (read or written). That is the whole conversation Claude was
    given, which is what makes a turn slow to start."""
    if not isinstance(usage, dict):
        return 0
    return sum(_int(usage.get(k)) for k in ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens"))


def result_context(usage):
    """The conversation's size from a turn's `result`: its usage adds up every API call of the turn (a turn with
    tool calls reads the conversation several times), so take the last call's, which Claude Code lists last in
    `iterations`. Without it, 0: the caller falls back to the turn's last assistant message."""
    its = usage.get("iterations") if isinstance(usage, dict) else None
    if isinstance(its, list) and its and isinstance(its[-1], dict):
        return context_tokens(its[-1])
    return 0


def terminate(proc):
    try:
        os.killpg(proc.pid, signal.SIGTERM)
    except OSError:
        return
    for _ in range(50):
        if proc.poll() is not None:
            return
        time.sleep(0.1)
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except OSError:
        pass


def safe_name(name):
    keep = "".join(c if c.isalnum() or c in "._- " else "_" for c in name).strip(" .")
    return (keep or "file")[:120]


def capabilities():
    """What the PC can do with audio and video before Claude sees them (both optional)."""
    whisper = shutil.which("whisper-cli") or shutil.which("whisper-cpp")
    model = os.environ.get("WHISPER_MODEL") or ""
    return {"ffmpeg": bool(shutil.which("ffmpeg")), "whisper": bool(whisper and model and Path(model).is_file())}


def preprocess_media(path, mime):
    """Adds a transcript (whisper.cpp) and a few frames (ffmpeg) next to an audio/video file, when the tools exist.
    Returns lines telling Claude where they are. Fixed argv lists only; the file name is a path argument."""
    notes = []
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        return notes
    base = path.with_name(path.name + ".agent")
    base.mkdir(exist_ok=True)
    wav = base / "audio-16k.wav"
    r = subprocess.run([ffmpeg, "-nostdin", "-y", "-loglevel", "error", "-i", str(path), "-vn", "-ac", "1",
                        "-ar", "16000", str(wav)], capture_output=True, timeout=PREPROCESS_TIMEOUT)
    whisper = shutil.which("whisper-cli") or shutil.which("whisper-cpp")
    model = os.environ.get("WHISPER_MODEL") or ""
    if r.returncode == 0 and wav.is_file() and whisper and Path(model).is_file():
        out = base / "transcript"
        w = subprocess.run([whisper, "-m", model, "-f", str(wav), "-otxt", "-of", str(out), "-np"],
                           capture_output=True, timeout=PREPROCESS_TIMEOUT)
        if w.returncode == 0 and Path(str(out) + ".txt").is_file():
            notes.append(f"Transcript made on this PC (whisper.cpp): {out}.txt")
    if mime.startswith("video/"):
        r = subprocess.run([ffmpeg, "-nostdin", "-y", "-loglevel", "error", "-i", str(path), "-vf",
                            "fps=1/10,scale='min(1280,iw)':-2", "-frames:v", "6", str(base / "frame-%02d.jpg")],
                           capture_output=True, timeout=PREPROCESS_TIMEOUT)
        frames = sorted(base.glob("frame-*.jpg"))
        if frames:
            notes.append(f"Frames (one every 10 s): {', '.join(str(f) for f in frames)}")
    return notes


def main(argv):
    if len(argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    chat_dir = Path(argv[1])
    lock = open(chat_dir / "runner.lock", "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        return 0  # another runner already owns this chat
    runner = Runner(chat_dir)
    signal.signal(signal.SIGTERM, lambda *_: threading.Thread(target=runner.stop, daemon=True).start())
    runner.serve()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
