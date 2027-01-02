#!/usr/bin/env python3
"""Self-update for the Benchyard Agent (earlier called the claude-rc agent) (Python standard library only).

Layout (see ../install.sh):
    ~/.local/share/claude-control/<version>/   one folder per installed version
    ~/.local/share/claude-control/current      symlink to the active version
    ~/.local/share/claude-control/previous     symlink to the one before (for rollback)

An update lists the repository's releases (never `releases/latest`, which is the Android app's),
picks the newest `linux-agent-v<x.y.z>` tag, downloads its tarball and SHA256SUMS, checks the
hash, unpacks it next to the others, switches `current`, and re-activates (units + restart of the
page). Anything it can't verify is refused and the running version stays. Remote Control sessions
run in their own systemd scopes (claude-rc.sh), so restarting the page doesn't touch them.

Each release carries the same files twice: benchyard-agent-<version>.tar.gz and, for agents installed before the
rename (whose updater only knows that name and folder), claude-control-<version>.tar.gz. Both are listed in
SHA256SUMS; the checksum of the tarball that is downloaded is the one used.

Usage: agent_update.py check | update | rollback
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request
from pathlib import Path

REPO = "ServerTooling/DellServerTools"
RELEASES_URL = f"https://api.github.com/repos/{REPO}/releases?per_page=100"
TAG_RE = re.compile(r"linux-agent-v(\d+)\.(\d+)\.(\d+)")
VERSION_RE = re.compile(r"\d+\.\d+\.\d+")
HERE = Path(__file__).resolve().parent
MAX_DOWNLOAD = 20 * 1024 * 1024


class UpdateError(Exception):
    """The update was refused or failed; the running version is untouched."""


def base_dir():
    data = os.environ.get("XDG_DATA_HOME") or str(Path.home() / ".local" / "share")
    return Path(os.environ.get("CLAUDE_CONTROL_HOME") or Path(data) / "claude-control")


def installed_version(root=HERE.parent):
    try:
        v = (Path(root) / "VERSION").read_text().strip()
    except OSError:
        return "dev"
    return v if VERSION_RE.fullmatch(v) else "dev"


def parse_version(text):
    m = VERSION_RE.fullmatch(text or "")
    return tuple(int(x) for x in text.split(".")) if m else None


def newest_release(releases):
    """The newest published linux-agent release in a GitHub releases listing, or None.
    Drafts, pre-releases and other components' tags (the app's build-N / vX, pve-runners-v…) are skipped."""
    best = None
    for r in releases if isinstance(releases, list) else []:
        if not isinstance(r, dict) or r.get("draft") or r.get("prerelease"):
            continue
        m = TAG_RE.fullmatch(str(r.get("tag_name", "")))
        if not m:
            continue
        version = tuple(int(x) for x in m.groups())
        if best is None or version > best[0]:
            best = (version, r)
    if best is None:
        return None
    _, r = best
    assets = {a.get("name"): a.get("browser_download_url") for a in r.get("assets", []) if isinstance(a, dict)}
    # The version as the tag spells it: a date version keeps its zero-padded month (2027.01.1), which names the
    # tarball and the VERSION inside it. Agents up to 1.6.x rebuilt it from the numbers (2027.1.1); the release
    # ships copies under that spelling for them (build-release.sh).
    return {"version": r["tag_name"].removeprefix("linux-agent-v"), "tag": r["tag_name"], "assets": assets}


# Tarball name prefixes in order of preference: the product name, then the one before the rename.
TARBALL_PREFIXES = ("benchyard-agent", "claude-control")


def tarball_name(version, prefix=TARBALL_PREFIXES[0]):
    return f"{prefix}-{version}.tar.gz"


def _get(url, limit=MAX_DOWNLOAD, opener=None):
    req = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json",
                                               "User-Agent": "benchyard-agent"})
    try:
        with (opener or urllib.request.urlopen)(req, timeout=60) as r:
            data = r.read(limit + 1)
    except Exception as e:  # network, DNS, HTTP errors: all mean "can't update now"
        raise UpdateError(f"can't reach GitHub ({e})") from e
    if len(data) > limit:
        raise UpdateError(f"{url} is larger than expected")
    return data


def latest(fetch=_get):
    try:
        releases = json.loads(fetch(RELEASES_URL, 5 * 1024 * 1024))
    except ValueError as e:
        raise UpdateError("GitHub sent something that isn't a releases list") from e
    return newest_release(releases)


def check(fetch=_get):
    current = installed_version()
    rel = latest(fetch)
    newest = rel["version"] if rel else None
    available = bool(rel) and (parse_version(current) is None or parse_version(newest) > parse_version(current))
    return {"current": current, "latest": newest, "tag": rel["tag"] if rel else None, "available": available}


def expected_hash(sums_text, name):
    """SHA-256 for `name` from a sha256sum-style file, or None."""
    for line in sums_text.splitlines():
        parts = line.strip().split()
        if len(parts) == 2 and parts[1].lstrip("*") == name and re.fullmatch(r"[0-9a-fA-F]{64}", parts[0]):
            return parts[0].lower()
    return None


def unpack(tar_path, dest, version):
    """Unpacks benchyard-agent-<version>/ (or claude-control-<version>/) from the tarball into `dest` (which must
    not exist). Refuses links, devices, absolute paths and anything outside that one top folder."""
    with tarfile.open(tar_path, "r:gz") as tf:
        members = tf.getmembers()
        tops = {Path(m.name).parts[0] for m in members if Path(m.name).parts}
        tops_ok = [f"{p}-{version}" for p in TARBALL_PREFIXES if f"{p}-{version}" in tops]
        top = tops_ok[0] if len(tops) == 1 and tops_ok else f"{TARBALL_PREFIXES[0]}-{version}"
        for m in members:
            parts = Path(m.name).parts
            if (not parts or parts[0] != top or ".." in parts or Path(m.name).is_absolute()
                    or not (m.isfile() or m.isdir())):
                raise UpdateError(f"refusing tarball entry {m.name!r}")
        with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
            tf.extractall(tmp, members=members, filter="data")
            src = Path(tmp) / top
            if installed_version(src) != version:
                raise UpdateError("tarball's VERSION doesn't match its release tag")
            for script in ("claude-rc.sh", "install.sh"):
                if (src / script).exists():
                    (src / script).chmod(0o755)
            src.rename(dest)


def switch(base, version):
    """Points `current` at <version> (atomically) and `previous` at what it replaced."""
    current = base / "current"
    old = os.readlink(current) if current.is_symlink() else None
    if old and Path(old).name != version:
        _symlink(base / "previous", Path(old).name)
    _symlink(current, version)


def _symlink(link, target):
    tmp = link.with_name(f".{link.name}.{os.getpid()}")
    tmp.unlink(missing_ok=True)
    tmp.symlink_to(target)
    os.replace(tmp, link)


def prune(base):
    """Keeps only the versions `current` and `previous` point at."""
    keep = {os.readlink(base / n) for n in ("current", "previous") if (base / n).is_symlink()}
    keep = {Path(k).name for k in keep}
    for p in base.iterdir():
        if p.is_dir() and not p.is_symlink() and VERSION_RE.fullmatch(p.name) and p.name not in keep:
            shutil.rmtree(p, ignore_errors=True)


def install(rel, base=None, fetch=_get):
    """Downloads, verifies and unpacks release `rel` and makes it current. Returns the version."""
    base = base or base_dir()
    version = rel["version"]
    sums_url = rel["assets"].get("SHA256SUMS")
    names = [n for n in (tarball_name(version, p) for p in TARBALL_PREFIXES) if rel["assets"].get(n)]
    if not names or not sums_url:
        raise UpdateError(f"release {rel['tag']} has no {tarball_name(version)} and SHA256SUMS; not updating")
    base.mkdir(parents=True, exist_ok=True)
    sums = fetch(sums_url, 64 * 1024).decode("utf-8", "replace")
    # The first tarball that has its own line in SHA256SUMS; a line for the other name never vouches for it.
    name = next((n for n in names if expected_hash(sums, n)), None)
    if not name:
        raise UpdateError(f"SHA256SUMS of {rel['tag']} has no line for {names[0]}; not updating")
    url, want = rel["assets"][name], expected_hash(sums, name)
    data = fetch(url)
    got = hashlib.sha256(data).hexdigest()
    if got != want:
        raise UpdateError(f"{name} doesn't match SHA256SUMS (got {got[:12]}…, want {want[:12]}…); not updating")
    dest = base / version
    if dest.exists():
        shutil.rmtree(dest)
    with tempfile.NamedTemporaryFile(dir=base, suffix=".tar.gz") as f:
        f.write(data)
        f.flush()
        unpack(f.name, dest, version)
    switch(base, version)
    prune(base)
    return version


def rollback(base=None):
    base = base or base_dir()
    prev = base / "previous"
    if not prev.is_symlink() or not (base / os.readlink(prev)).is_dir():
        raise UpdateError("no previous version to go back to")
    target = Path(os.readlink(prev)).name
    switch(base, target)
    return target


def activate(base=None, detached=False):
    """Runs the now-current version's `install.sh --activate` (units, the benchyard-agent and claude-rc links, restart).
    From the page it runs detached in its own unit a moment later, so the HTTP answer gets out and
    the page's restart doesn't cut it off."""
    script = (base or base_dir()) / "current" / "install.sh"
    cmd = ["bash", str(script), "--activate"]
    if not detached:
        return subprocess.run(cmd).returncode
    if shutil.which("systemd-run"):
        r = subprocess.run(["systemd-run", "--user", "--quiet", "--collect", "--on-active=2",
                            f"--unit=claude-control-activate-{int(time.time())}", *cmd],
                           capture_output=True, text=True)
        if r.returncode == 0:
            return 0
    subprocess.Popen(cmd, start_new_session=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return 0


def update(detached=False, fetch=_get):
    """Checks and installs the newest release. Returns {"from", "to", "updated"}."""
    info = check(fetch)
    if not info["latest"]:
        raise UpdateError("no linux-agent release found on GitHub")
    if not info["available"]:
        return {"from": info["current"], "to": info["current"], "updated": False}
    version = install(latest(fetch), fetch=fetch)
    activate(detached=detached)
    return {"from": info["current"], "to": version, "updated": True}


def main(argv):
    cmd = argv[1] if len(argv) > 1 else "check"
    try:
        if cmd == "check":
            info = check()
            if info["available"]:
                print(f"{info['current']} installed; {info['latest']} is available (benchyard-agent update).")
            else:
                print(f"{info['current']} installed; up to date.")
        elif cmd == "update":
            r = update()
            print(f"Updated {r['from']} -> {r['to']}." if r["updated"] else f"{r['from']} is the newest; nothing to do.")
        elif cmd == "rollback":
            print(f"Back on {rollback()}.")
            activate()
        else:
            print("use: agent_update.py check | update | rollback", file=sys.stderr)
            return 1
    except UpdateError as e:
        print(f"benchyard-agent update: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
