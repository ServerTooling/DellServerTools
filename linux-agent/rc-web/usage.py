#!/usr/bin/env python3
"""Claude usage in the current 5-hour and 7-day windows, estimated from local transcripts (stdlib only).

Same method as Jarvis's usage_scan: every `assistant` line in Claude Code's own transcripts
(`~/.claude/projects/<folder>/<session>.jsonl`, plus `<session>/subagents/agent-*.jsonl`) carries
`message.usage` with four token counts. We add those up by time, session and folder.

LIMITS, ON PURPOSE: this is an estimate from this PC's transcripts, not Anthropic's numbers.
- Anthropic does not publish the plan's limits, so there is no percentage here, only tokens.
- Use on other devices or on claude.ai never shows up in these files.
- The 5-hour window follows the usual "session block" convention (as ccusage does): a block starts at the first
  message after the previous block ended (or after a 5-hour gap), rounded down to the hour (UTC), and lasts 5 hours.
  Anthropic's real window may start at a different moment.
- The 7-day window is rolling (the last 7 days); `resetsAt` is when its oldest message ages out. Anthropic's weekly
  reset is a fixed moment we can't see.
- Token totals add input, output, cache reads and cache writes, as Jarvis does; cache reads are most of a long
  chat, so the real weight toward a limit is lower than the sum. The four parts are reported separately.
- A message streamed over several transcript lines counts once (first line wins, by message and request id).

Scanning is bounded: only files touched in the last 7 days are read; each file is remembered by inode and read
offset, so a later call reads only appended bytes; hardlinked copies are read once; and the whole answer is cached
for CACHE_SECONDS. Responses carry folder names only, never paths.
"""
import json
import os
import threading
import time
from datetime import datetime, timezone
from pathlib import Path

BLOCK_SECONDS = 5 * 3600
WEEK_SECONDS = 7 * 24 * 3600
CACHE_SECONDS = 30
MAX_FILES = 3000                 # newest first; older ones are ignored
READ_BUDGET = 256 * 1024 * 1024  # bytes read per scan; beyond it the answer says `partial`
TOP = 20                         # rows in each "who spent it" list
_MARKER = b'"output_tokens"'     # only lines with a usage block are parsed
FIELDS = ("input", "output", "cacheRead", "cacheCreation")


def _count(v):
    return int(v) if isinstance(v, (int, float)) and not isinstance(v, bool) and v > 0 else 0


def _epoch(stamp):
    if not isinstance(stamp, str) or not stamp:
        return None
    try:
        t = datetime.fromisoformat(stamp[:-1] + "+00:00" if stamp.endswith("Z") else stamp)
        if t.tzinfo is None:
            t = t.replace(tzinfo=timezone.utc)
        return t.timestamp()
    except (ValueError, OverflowError, OSError):
        return None


class _File:
    """One transcript's remembered state: where reading stopped and the recent messages in it."""

    def __init__(self, dev, ino):
        self.dev, self.ino, self.offset = dev, ino, 0
        self.events = []     # (epoch, dedupe key or None, input, output, cacheRead, cacheCreation)
        self.keys = set()
        self.cwd = ""


def _parse(state, chunk):
    for raw in chunk.split(b"\n"):
        if _MARKER not in raw:
            continue
        try:
            line = json.loads(raw)
            msg = line["message"]
            usage = msg["usage"]
            if not isinstance(usage, dict):
                continue
        except (ValueError, KeyError, TypeError):
            continue
        if isinstance(line.get("cwd"), str) and line["cwd"]:
            state.cwd = line["cwd"]
        when = _epoch(line.get("timestamp"))
        if when is None:
            continue
        mid, rid = msg.get("id"), line.get("requestId")
        key = f"{mid}:{rid}" if isinstance(mid, str) and isinstance(rid, str) else None
        if key is not None:
            if key in state.keys:
                continue
            state.keys.add(key)
        state.events.append((when, key, _count(usage.get("input_tokens")), _count(usage.get("output_tokens")),
                             _count(usage.get("cache_read_input_tokens")),
                             _count(usage.get("cache_creation_input_tokens"))))


def _folder_name(cwd, home):
    """The folder's own name: never a path. A worktree reports the repository it belongs to."""
    if not cwd:
        return "unknown"
    parts = Path(cwd).parts
    for i in range(1, len(parts) - 1):
        if parts[i:i + 2] == (".claude", "worktrees"):
            return parts[i - 1]
    if home and Path(cwd) == Path(home):
        return "~"
    return Path(cwd).name or "/"


class UsageScanner:
    def __init__(self, projects_dir=None, home=None, clock=time.time):
        self.projects_dir = Path(projects_dir) if projects_dir else None
        self.home = home
        self.clock = clock
        self._files = {}
        self._cached = None
        self._lock = threading.Lock()

    def _root(self):
        return self.projects_dir or (Path(os.environ.get("CLAUDE_CONFIG_DIR") or Path.home() / ".claude") / "projects")

    def snapshot(self):
        with self._lock:
            now = self.clock()
            if self._cached and 0 <= now - self._cached[0] < CACHE_SECONDS:
                return self._cached[1]
            out = self._compute(now)
            self._cached = (now, out)
            return out

    # ------------------------------------------------------------------ scanning

    def _scan(self, root, now):
        """Read what is new. Returns ({path: _File}, partial)."""
        cutoff = now - WEEK_SECONDS
        found = []
        try:
            found.extend(root.glob("*/*.jsonl"))
            found.extend(root.glob("*/*/subagents/*.jsonl"))
        except OSError:
            pass
        stats = []
        for path in found:
            try:
                st = path.stat()
            except OSError:
                continue
            if st.st_mtime >= cutoff:
                stats.append((st.st_mtime, path, st))
        stats.sort(key=lambda t: t[0], reverse=True)
        seen, live, budget, partial = set(), {}, READ_BUDGET, False
        for _, path, st in stats[:MAX_FILES]:
            ident = (st.st_dev, st.st_ino)
            if ident in seen:
                continue                      # a hardlinked copy of a file already counted
            seen.add(ident)
            state = self._files.get(str(path))
            if state is None or (state.dev, state.ino) != ident or st.st_size < state.offset:
                state = _File(*ident)
            live[str(path)] = state
            if st.st_size == state.offset:
                continue
            if budget <= 0:
                partial = True
                continue
            try:
                with open(path, "rb") as fh:
                    fh.seek(state.offset)
                    chunk = fh.read(min(st.st_size - state.offset, budget))
            except OSError:
                continue
            cut = chunk.rfind(b"\n")           # a half-written last line waits for the next scan
            if cut < 0:
                partial = partial or len(chunk) < st.st_size - state.offset
                continue
            budget -= cut + 1
            if state.offset + cut + 1 < st.st_size:
                partial = True
            _parse(state, chunk[:cut + 1])
            state.offset += cut + 1
            state.events = [e for e in state.events if e[0] >= cutoff]
        self._files = live
        return live, partial

    # ------------------------------------------------------------------ the answer

    def _compute(self, now):
        root = self._root()
        files, partial = self._scan(root, now)
        home = self.home if self.home is not None else str(Path.home())
        cutoff = now - WEEK_SECONDS
        rows, seen = [], set()   # (when, session, folder, counts)
        for path, state in files.items():
            session = Path(path).relative_to(root).parts[1].removesuffix(".jsonl")
            folder = _folder_name(state.cwd, home)
            for when, key, *counts in state.events:
                if when < cutoff or when > now:
                    continue
                if key is not None:
                    if key in seen:
                        continue          # the same message copied into a resumed session's file
                    seen.add(key)
                rows.append((when, session, folder, counts))
        rows.sort(key=lambda r: r[0])

        # 5-hour block: the one containing `now`, if any.
        block_start = last = None
        for when, *_ in rows:
            if block_start is None or when >= block_start + BLOCK_SECONDS or when - last >= BLOCK_SECONDS:
                block_start = when - when % 3600
            last = when
        five_start = block_start if block_start is not None and now < block_start + BLOCK_SECONDS else None

        week, five = [0] * 4, [0] * 4
        by_session, by_folder = {}, {}
        for when, session, folder, counts in rows:
            in_five = five_start is not None and when >= five_start
            for i, c in enumerate(counts):
                week[i] += c
                if in_five:
                    five[i] += c
            for table, k in ((by_session, (session, folder)), (by_folder, folder)):
                e = table.setdefault(k, {"sevenDayTokens": 0, "fiveHourTokens": 0, "lastAt": 0})
                e["sevenDayTokens"] += sum(counts)
                if in_five:
                    e["fiveHourTokens"] += sum(counts)
                e["lastAt"] = int(max(e["lastAt"], when))

        def window(counts, start, resets):
            return {"tokens": {**dict(zip(FIELDS, counts)), "total": sum(counts)},
                    "startedAt": None if start is None else int(start),
                    "resetsAt": None if resets is None else int(resets)}

        sessions = [{"session": k[0], "folder": k[1], **v} for k, v in by_session.items()]
        folders = [{"name": k, **v} for k, v in by_folder.items()]
        for lst in (sessions, folders):
            lst.sort(key=lambda e: (e["sevenDayTokens"], e["lastAt"]), reverse=True)
        return {
            "estimate": True,
            "measured": bool(rows),
            "partial": partial,
            "fiveHour": {**window(five, five_start, None if five_start is None else five_start + BLOCK_SECONDS),
                         "active": five_start is not None},
            "sevenDay": window(week, now - WEEK_SECONDS, rows[0][0] + WEEK_SECONDS if rows else None),
            "sessions": sessions[:TOP],
            "folders": folders[:TOP],
            "sampledAt": int(now),
        }
