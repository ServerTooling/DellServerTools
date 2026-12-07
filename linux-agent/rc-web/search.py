"""Search over Claude conversation transcripts and memory notes (GET /api/v1/search), stdlib only.

The query is literal text (case-insensitive), never a pattern. The scan is bounded by files, bytes, time and
results; when a bound stops it early the answer says so (`partial`, `reason`). Only short snippets leave the PC.
Only the transcript folders of the listed project folders and the memory folder are read, and symlinks are never
followed, so a link can't lead a scan outside them. Queries are not logged.
"""
import json
import os
import time
from pathlib import Path

import memory

QUERY_MIN, QUERY_MAX = 2, 100
MAX_FILES = 400                  # transcripts per scan, newest first
MAX_BYTES = 64 * 1024 * 1024     # read per scan
MAX_LINE = 1024 * 1024           # a single transcript line larger than this is skipped
TIME_LIMIT = 4.0                 # seconds
MAX_CHATS = 30
MAX_NOTES = 30
SNIPPETS_PER_CHAT = 3
SNIPPET = 160                    # characters
CONTEXT = 50                     # characters kept before a hit


class SearchError(Exception):
    def __init__(self, status, code, message):
        super().__init__(message)
        self.status, self.code = status, code


def clean_query(q):
    if not isinstance(q, str):
        raise SearchError(400, "bad_request", "q is required")
    q = " ".join(q.split())
    if len(q) < QUERY_MIN or len(q) > QUERY_MAX:
        raise SearchError(400, "bad_request", f"q is {QUERY_MIN} to {QUERY_MAX} characters")
    return q


def snippet(text, needle_lower):
    """A one-line excerpt around the first hit (`needle_lower` is lower case), or None without one."""
    flat = " ".join(text.split())
    i = flat.lower().find(needle_lower)
    if i < 0:
        return None
    a = max(0, i - CONTEXT)
    b = min(len(flat), a + SNIPPET)
    return ("…" if a else "") + flat[a:b] + ("…" if b < len(flat) else "")


def _texts(obj):
    """The human text of one transcript entry: user and assistant prose, not tool input or results."""
    if obj.get("type") not in ("user", "assistant"):
        return
    msg = obj.get("message")
    content = msg.get("content") if isinstance(msg, dict) else None
    if isinstance(content, str):
        yield content
    elif isinstance(content, list):
        for part in content:
            if isinstance(part, dict) and part.get("type") == "text" and isinstance(part.get("text"), str):
                yield part["text"]


def _regular(p):
    try:
        return p.is_file() and not p.is_symlink()
    except OSError:
        return False


class Budget:
    def __init__(self, clock):
        self.clock, self.start = clock, clock()
        self.files = self.bytes = 0
        self.reason = None

    def stop(self, why):
        self.reason = self.reason or why
        return True

    def spent(self):
        if self.clock() - self.start > TIME_LIMIT:
            return self.stop("time")
        return self.bytes > MAX_BYTES and self.stop("bytes")


def _scan_file(path, needle, raw_words, budget):
    out = []
    try:
        with open(path, "rb") as fh:
            for raw in fh:
                budget.bytes += len(raw)
                if len(raw) > MAX_LINE:
                    continue
                low = raw.lower()
                if raw_words is not None and not all(w in low for w in raw_words):
                    if budget.spent():
                        break
                    continue
                try:
                    obj = json.loads(raw)
                except ValueError:
                    continue
                if isinstance(obj, dict):
                    for text in _texts(obj):
                        s = snippet(text, needle)
                        if s:
                            out.append(s)
                            break
                if len(out) >= SNIPPETS_PER_CHAT or budget.spent():
                    break
    except OSError:
        pass
    return out


def search_chats(needle, projects, title_of, budget):
    """projects: folder name -> that folder's transcript directory. Newest conversations are scanned first."""
    # A quick check on the raw JSON line before decoding it: every word must be in it. Not the phrase itself, since in
    # the raw line the words may be apart by an escaped newline or several spaces, which snippet() treats as one space.
    raw_words = [w.encode() for w in needle.split()] if needle.isascii() and not any(c in needle for c in '"\\') else None
    files = []
    for folder, d in projects.items():
        try:
            if d.is_symlink() or not d.is_dir():
                continue
            for p in d.glob("*.jsonl"):
                if _regular(p):
                    files.append((p.stat().st_mtime, folder, p))
        except OSError:
            continue
    files.sort(key=lambda t: t[0], reverse=True)
    hits = []
    for mtime, folder, p in files:
        if budget.files >= MAX_FILES:
            budget.stop("files")
            break
        if budget.spent() or budget.reason:
            break
        budget.files += 1
        found = _scan_file(p, needle, raw_words, budget)
        if found:
            hits.append({"folder": folder, "session": p.stem, "title": title_of(p), "updated": int(mtime),
                         "snippets": found})
            if len(hits) >= MAX_CHATS:
                budget.stop("results")
                break
    return hits


def search_notes(needle, budget):
    hits = []
    with memory._LOCK:
        files = sorted(memory._files(memory.root()).items())
    for name, path in files:
        if budget.spent():
            break
        try:
            text = path.read_text(encoding="utf-8", errors="replace")
            description, mtype, body = memory._parse(text)
            mtime = int(path.stat().st_mtime)
        except OSError:
            continue
        s = snippet(description, needle) or snippet(body, needle) or (name if needle in name else None)
        if s:
            hits.append({"name": name, "description": description, "type": mtype, "updated": mtime,
                         "snippet": s})
            if len(hits) >= MAX_NOTES:
                budget.stop("results")
                break
    return hits


def run(q, projects, title_of, clock=time.monotonic):
    needle = clean_query(q).lower()
    budget = Budget(clock)
    notes = search_notes(needle, budget)
    chats = search_chats(needle, projects, title_of, budget)
    return {"chats": chats, "notes": notes, "partial": budget.reason is not None, "reason": budget.reason,
            "scannedFiles": budget.files}
