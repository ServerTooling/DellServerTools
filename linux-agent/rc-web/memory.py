"""The assistant's long-term memory: a folder of plain Markdown files, one fact per file, plus a MEMORY.md index.

The format is Claude Code's own memory format, so a Claude session pointed at this folder reads it natively:

    <name>.md   ---, name, description, metadata: type (user|feedback|project|reference), ---, then the body
    MEMORY.md   one `- [<name>](<name>.md) — <description>` line per memory

Names are kebab-case slugs and the only thing that ever becomes a file name, so a request can't reach outside the
folder. The files are the source of truth; the index is rewritten from them after every change, so it can't drift
(a line for a file that is gone, or a file without a line). Writes go through a temp file and `os.replace`.
"""
import os
import re
import tempfile
import threading
from pathlib import Path

TYPES = ("user", "feedback", "project", "reference")
INDEX = "MEMORY.md"
NAME_RE = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")
NAME_MAX = 60
DESCRIPTION_MAX = 240
BODY_MAX = 16 * 1024  # bytes (UTF-8)
MAX_MEMORIES = 500

_LOCK = threading.Lock()


class MemoryFailure(Exception):
    def __init__(self, status, code, message):
        super().__init__(message)
        self.status, self.code = status, code


def _bad(message):
    return MemoryFailure(400, "bad_request", message)


def root():
    base = os.environ.get("CLAUDE_CONTROL_MEMORY")
    if base:
        return Path(base)
    data = os.environ.get("XDG_DATA_HOME") or str(Path.home() / ".local" / "share")
    return Path(data) / "claude-control" / "memory"


def valid_name(name):
    return isinstance(name, str) and len(name) <= NAME_MAX and bool(NAME_RE.fullmatch(name))


def _check_name(name):
    if not valid_name(name):
        raise _bad("name must be a kebab-case slug (a-z, 0-9, single dashes, at most 60 characters)")
    return name


def one_line(text):
    """Whatever the text was, as one line: a description or index hook must never add lines to a file."""
    return " ".join(str(text or "").split())


def _clean(description, mtype, body):
    if not isinstance(description, str) or not isinstance(body, str):
        raise _bad("description and body are strings")
    description = one_line(description)
    if not description:
        raise _bad("description is required")
    if len(description) > DESCRIPTION_MAX:
        raise _bad(f"description is at most {DESCRIPTION_MAX} characters")
    if mtype not in TYPES:
        raise _bad("type is one of " + ", ".join(TYPES))
    if "\x00" in body:
        raise _bad("body has a NUL byte")
    if len(body.encode()) > BODY_MAX:
        raise MemoryFailure(413, "too_large", f"body is at most {BODY_MAX} bytes")
    return description, mtype, body.strip("\n")


def _render(name, description, mtype, body):
    return f"---\nname: {name}\ndescription: {description}\nmetadata:\n  type: {mtype}\n---\n\n{body}\n"


def _parse(text):
    """(description, type, body) from a memory file; files edited by hand may lack parts, so be lenient."""
    description, mtype, body = "", "", text
    lines = text.split("\n")
    if lines and lines[0].strip() == "---":
        end = next((i for i in range(1, len(lines)) if lines[i].strip() == "---"), None)
        if end is not None:
            for line in lines[1:end]:
                key, _, value = line.strip().partition(":")
                if key == "description":
                    description = one_line(value)
                elif key == "type":
                    mtype = value.strip()
            body = "\n".join(lines[end + 1:]).strip("\n")
    return description, mtype, body


def _atomic_write(path, text):
    fd, tmp = tempfile.mkstemp(prefix=".tmp-", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(text)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    except BaseException:
        Path(tmp).unlink(missing_ok=True)
        raise


def _files(d):
    """Memory files that are regular files (symlinks are ignored), by name."""
    if not d.is_dir():
        return {}
    out = {}
    for p in d.iterdir():
        if p.suffix == ".md" and valid_name(p.stem) and p.is_file() and not p.is_symlink():
            out[p.stem] = p
    return out


def _entry(name, path, full=False):
    text = path.read_text(encoding="utf-8", errors="replace")
    description, mtype, body = _parse(text)
    e = {"name": name, "description": description, "type": mtype,
         "size": len(text.encode()), "updated": int(path.stat().st_mtime)}
    if full:
        e["body"] = body
    return e


def _reindex(d):
    lines = []
    for name, path in sorted(_files(d).items()):
        description = _parse(path.read_text(encoding="utf-8", errors="replace"))[0]
        lines.append(f"- [{name}]({name}.md) — {description}" if description else f"- [{name}]({name}.md)")
    _atomic_write(d / INDEX, "\n".join(lines) + ("\n" if lines else ""))


def _dir():
    d = root()
    d.mkdir(parents=True, exist_ok=True, mode=0o700)
    return d


def list_memories():
    with _LOCK:
        return {"memories": [_entry(n, p) for n, p in sorted(_files(root()).items())]}


def read(name):
    _check_name(name)
    with _LOCK:
        path = _files(root()).get(name)
        if path is None:
            raise MemoryFailure(404, "unknown_memory", "No such memory.")
        return {"memory": _entry(name, path, full=True)}


def add(name, description, mtype, body):
    _check_name(name)
    description, mtype, body = _clean(description, mtype, body)
    with _LOCK:
        d = _dir()
        files = _files(d)
        if name in files:
            raise MemoryFailure(409, "exists", "A memory with that name exists; edit it instead.")
        if len(files) >= MAX_MEMORIES:
            raise MemoryFailure(409, "too_many", f"At most {MAX_MEMORIES} memories; delete some first.")
        _atomic_write(d / f"{name}.md", _render(name, description, mtype, body))
        _reindex(d)
        return {"memory": _entry(name, d / f"{name}.md", full=True)}


def edit(name, description, mtype, body):
    _check_name(name)
    description, mtype, body = _clean(description, mtype, body)
    with _LOCK:
        d = _dir()
        if name not in _files(d):
            raise MemoryFailure(404, "unknown_memory", "No such memory.")
        _atomic_write(d / f"{name}.md", _render(name, description, mtype, body))
        _reindex(d)
        return {"memory": _entry(name, d / f"{name}.md", full=True)}


def delete(name):
    _check_name(name)
    with _LOCK:
        d = _dir()
        path = _files(d).get(name)
        if path is None:
            raise MemoryFailure(404, "unknown_memory", "No such memory.")
        path.unlink()
        _reindex(d)
    return {"ok": True}
