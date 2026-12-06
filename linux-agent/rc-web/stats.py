#!/usr/bin/env python3
"""Host health and per-session resource use (standard library only, no root needed).

Host figures come from /proc and the home filesystem. Each Remote Control session runs in its own
systemd user scope, `claude-rc-<folder>-<start epoch>.scope` (see ../claude-rc.sh), so its CPU time,
memory and process count are that scope's cgroup counters, and its age comes from the scope's name.

CPU percentages need two readings: `collect()` takes one, waits SAMPLE_SECONDS, and takes another.
Session CPU is a share of the whole host (all cores), so it adds up with the host figure.
"""
import os
import re
import shutil
import stat as statmod
import subprocess
import threading
import time
from pathlib import Path

SAMPLE_SECONDS = 0.5
DISK_TTL = 300           # folder sizes are re-measured at most every 5 minutes, in the background


def _read(path):
    try:
        return Path(path).read_text()
    except OSError:
        return None


def cpu_times(proc):
    """(busy, total) jiffies over all CPUs from /proc/stat, or None."""
    text = _read(Path(proc) / "stat") or ""
    for line in text.splitlines():
        if line.startswith("cpu "):
            v = [int(x) for x in line.split()[1:]]
            idle = v[3] + (v[4] if len(v) > 4 else 0)  # idle + iowait
            total = sum(v[:8])                          # guest time is already in user/nice
            return total - idle, total
    return None


def meminfo(proc):
    """MemTotal, MemAvailable, SwapTotal, SwapFree in bytes (missing ones are 0)."""
    out = {"MemTotal": 0, "MemAvailable": 0, "SwapTotal": 0, "SwapFree": 0}
    for line in (_read(Path(proc) / "meminfo") or "").splitlines():
        key, _, rest = line.partition(":")
        if key in out and rest.split():
            out[key] = int(rest.split()[0]) * 1024
    return out


def loadavg(proc):
    parts = (_read(Path(proc) / "loadavg") or "").split()
    try:
        return [float(x) for x in parts[:3]]
    except ValueError:
        return []


def uptime(proc):
    parts = (_read(Path(proc) / "uptime") or "").split()
    try:
        return float(parts[0])
    except (IndexError, ValueError):
        return None


def user_cgroup_dirs(proc, cgroup_root):
    """Where this user's systemd scopes live: the user@UID.service cgroup and its app.slice."""
    own = ""
    for line in (_read(Path(proc) / "self" / "cgroup") or "").splitlines():
        if line.startswith("0::"):
            own = line[3:]
    m = re.match(r"(.*/user@\d+\.service)(/|$)", own)
    if not m:
        return []
    base = Path(cgroup_root) / m.group(1).lstrip("/")
    return [base / "app.slice", base]


def find_scope(dirs, session):
    """The newest `<session>-<epoch>.scope` cgroup and its start epoch, or (None, None)."""
    pattern = re.compile(re.escape(session) + r"-(\d+)\.scope")
    best = (None, None)
    for d in dirs:
        try:
            entries = list(d.iterdir())
        except OSError:
            continue
        for e in entries:
            m = pattern.fullmatch(e.name)
            if m and (best[1] is None or int(m.group(1)) > best[1]):
                best = (e, int(m.group(1)))
    return best


def cgroup_cpu_usec(scope):
    for line in (_read(scope / "cpu.stat") or "").splitlines():
        if line.startswith("usage_usec "):
            return int(line.split()[1])
    return None


def cgroup_memory(scope):
    """(memory the session holds, page cache it has touched) in bytes. The cache is given back
    under pressure, so it isn't counted as used."""
    stat = {}
    for line in (_read(scope / "memory.stat") or "").splitlines():
        k, _, v = line.partition(" ")
        if v.strip().isdigit():
            stat[k] = int(v)
    if "anon" in stat:
        return stat["anon"] + stat.get("kernel", 0), stat.get("file", 0)
    current = (_read(scope / "memory.current") or "").strip()
    return (int(current) if current.isdigit() else 0), 0


def cgroup_pids(scope):
    v = (_read(scope / "pids.current") or "").strip()
    return int(v) if v.isdigit() else 0


def collect(sessions, proc="/proc", cgroup_root="/sys/fs/cgroup", disk_path=None,
            sleep=time.sleep, clock=time.time, monotonic=time.monotonic):
    """Host health plus one entry per running session. `sessions` maps a folder name to its
    screen session name (claude-rc-<folder>)."""
    dirs = user_cgroup_dirs(proc, cgroup_root)
    scopes = {}
    for folder, session in sessions.items():
        scope, started = find_scope(dirs, session)
        if scope is not None:
            scopes[folder] = (scope, started)

    t0, cpu0 = monotonic(), cpu_times(proc)
    use0 = {f: cgroup_cpu_usec(s) for f, (s, _) in scopes.items()}
    sleep(SAMPLE_SECONDS)
    t1, cpu1 = monotonic(), cpu_times(proc)
    use1 = {f: cgroup_cpu_usec(s) for f, (s, _) in scopes.items()}

    cores = os.cpu_count() or 1
    host_cpu = None
    if cpu0 and cpu1 and cpu1[1] > cpu0[1]:
        host_cpu = round(100.0 * (cpu1[0] - cpu0[0]) / (cpu1[1] - cpu0[1]), 1)

    now = clock()
    elapsed = max(t1 - t0, 1e-6)
    out_sessions = []
    for folder, (scope, started) in sorted(scopes.items()):
        cpu = None
        if use0.get(folder) is not None and use1.get(folder) is not None:
            cpu = round(max(0.0, 100.0 * (use1[folder] - use0[folder]) / (elapsed * 1e6 * cores)), 1)
        memory, cache = cgroup_memory(scope)
        out_sessions.append({"name": folder, "cpuPercent": cpu, "memoryBytes": memory, "cacheBytes": cache,
                             "processes": cgroup_pids(scope), "startedAt": started,
                             "ageSeconds": max(0, int(now - started))})

    mem = meminfo(proc)
    disk_path = Path(disk_path or Path.home())
    try:
        du = shutil.disk_usage(disk_path)
        disk = {"diskTotalBytes": du.total, "diskFreeBytes": du.free}
    except OSError:
        disk = {"diskTotalBytes": 0, "diskFreeBytes": 0}
    up = uptime(proc)
    host = {"cpuPercent": host_cpu, "cores": cores, "load": loadavg(proc),
            "memTotalBytes": mem["MemTotal"], "memAvailableBytes": mem["MemAvailable"],
            "swapTotalBytes": mem["SwapTotal"], "swapFreeBytes": mem["SwapFree"], **disk,
            "uptimeSeconds": int(up) if up is not None else None,
            "bootTime": int(now - up) if up is not None else None}
    return {"host": host, "sessions": out_sessions, "sampledAt": int(now)}


def dir_size(path, seen=None):
    """Bytes `path` takes on disk (allocated blocks), without following links or leaving its
    filesystem, counting hard-linked files once."""
    seen = set() if seen is None else seen
    total = 0
    try:
        root_dev = os.lstat(path).st_dev
    except OSError:
        return 0
    stack = [str(path)]
    while stack:
        d = stack.pop()
        try:
            it = os.scandir(d)
        except OSError:
            continue
        with it:
            for e in it:
                try:
                    st = e.stat(follow_symlinks=False)
                except OSError:
                    continue
                if (st.st_dev, st.st_ino) in seen:
                    continue
                seen.add((st.st_dev, st.st_ino))
                total += getattr(st, "st_blocks", 0) * 512
                if statmod.S_ISDIR(st.st_mode) and st.st_dev == root_dev:
                    stack.append(e.path)
    return total


def worktrees(path, run=subprocess.run):
    """The repository's linked worktrees (not the main one): [{"path", "branch", "prunable"}]."""
    try:
        r = run(["git", "-C", str(path), "worktree", "list", "--porcelain"], capture_output=True, text=True, timeout=15)
    except (OSError, subprocess.SubprocessError):
        return []
    if r.returncode != 0:
        return []
    out, cur = [], None
    for line in r.stdout.splitlines() + [""]:
        if line.startswith("worktree "):
            cur = {"path": line[len("worktree "):], "branch": None, "prunable": False}
        elif cur is not None and line.startswith("branch "):
            cur["branch"] = line[len("branch "):].removeprefix("refs/heads/")
        elif cur is not None and line == "detached":
            cur["branch"] = None
        elif cur is not None and line.startswith("prunable"):
            cur["prunable"] = True
        elif line == "" and cur is not None:
            out.append(cur)
            cur = None
    return out[1:]  # the first entry is the main worktree, the folder itself


def folder_disk(path, home=None, run=subprocess.run):
    """How much a folder takes, and each of its worktrees (inside the folder, e.g. .claude/worktrees/,
    or elsewhere). `sizeBytes` is the folder plus worktrees outside it, so nothing is counted twice."""
    home = str(home or Path.home())
    path = Path(path)
    size = dir_size(path)
    trees = []
    for w in worktrees(path, run):
        wp = Path(w["path"])
        w_size = 0 if w["prunable"] else dir_size(wp)
        inside = str(wp).startswith(str(path) + os.sep)
        if not inside:
            size += w_size
        shown = os.path.relpath(wp, path) if inside else str(wp).replace(home, "~", 1)
        trees.append({"path": shown, "branch": w["branch"], "sizeBytes": w_size, "prunable": w["prunable"]})
    return {"sizeBytes": size, "worktreesBytes": sum(t["sizeBytes"] for t in trees), "worktrees": trees}


def without_deleted(disk, path):
    """A measured `folder_disk` without the worktrees deleted since: the measurement can be old (it is only
    renewed when someone asks), and a deleted worktree would still ask to be cleaned up."""
    def there(t):  # a prunable one had no folder when measured either; git still lists it
        return t["prunable"] or os.path.lexists(os.path.join(path, os.path.expanduser(t["path"])))

    trees = [t for t in disk["worktrees"] if there(t)]
    gone = sum(t["sizeBytes"] for t in disk["worktrees"]) - sum(t["sizeBytes"] for t in trees)
    return {**disk, "sizeBytes": max(0, disk["sizeBytes"] - gone),
            "worktreesBytes": max(0, disk["worktreesBytes"] - gone), "worktrees": trees}


class DiskSizes:
    """Folder sizes, measured in a background thread at most every DISK_TTL seconds, so a stats call
    never waits for a walk of the disk. Until the first walk finishes a folder has no entry."""

    def __init__(self, measure=folder_disk, ttl=DISK_TTL, clock=time.time, background=True):
        self.measure, self.ttl, self.clock, self.background = measure, ttl, clock, background
        self._lock = threading.Lock()
        self._sizes, self._measured, self._running = {}, None, False

    def get(self, folders):
        """{folder name: {..., "measuredAt"}} for the given {name: path}; starts a refresh when stale."""
        with self._lock:
            stale = self._measured is None or self.clock() - self._measured >= self.ttl
            start = stale and not self._running
            if start:
                self._running = True
        if start:
            if self.background:
                threading.Thread(target=self._refresh, args=(dict(folders),), daemon=True).start()
            else:
                self._refresh(dict(folders))
        with self._lock:
            sizes = {n: v for n, v in self._sizes.items() if n in folders}
        return {n: without_deleted(v, folders[n]) for n, v in sizes.items()}

    def _refresh(self, folders):
        sizes = {}
        try:
            for name, path in folders.items():
                try:
                    sizes[name] = {**self.measure(path), "measuredAt": int(self.clock())}
                except Exception:  # an unreadable folder shouldn't stop the others
                    continue
        finally:
            with self._lock:
                self._sizes, self._measured, self._running = sizes, self.clock(), False
