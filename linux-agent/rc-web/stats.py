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
import time
from pathlib import Path

SAMPLE_SECONDS = 0.5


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
