"""Host health and per-session resource use, read from a fake /proc and cgroup tree."""
import tempfile
import unittest
from pathlib import Path

import helpers  # noqa: F401  (puts rc-web on sys.path)
import stats

GB = 1024 ** 3


class FakeSystem:
    """A /proc and /sys/fs/cgroup with one user's systemd scopes. `tick()` advances the counters
    the way half a second of work would."""

    def __init__(self):
        root = Path(tempfile.mkdtemp())
        self.proc, self.cgroup = root / "proc", root / "cgroup"
        (self.proc / "self").mkdir(parents=True)
        user = "user.slice/user-1000.slice/user@1000.service"
        (self.proc / "self" / "cgroup").write_text(f"0::/{user}/app.slice/claude-rc-web.service\n")
        (self.proc / "meminfo").write_text(
            "MemTotal:       32000000 kB\nMemFree:         1000000 kB\nMemAvailable:   24000000 kB\n"
            "SwapTotal:       8000000 kB\nSwapFree:        7000000 kB\n")
        (self.proc / "loadavg").write_text("0.52 0.40 0.31 1/900 12345\n")
        (self.proc / "uptime").write_text("90061.50 1000000.00\n")
        self.app = self.cgroup / user / "app.slice"
        self.busy, self.total = 1000, 10000
        self.scopes = {}
        self.write_stat()

    def write_stat(self):
        idle = self.total - self.busy
        # cpu user nice system idle iowait irq softirq steal
        (self.proc / "stat").write_text(f"cpu  {self.busy} 0 0 {idle} 0 0 0 0 0 0\ncpu0 1 0 0 1 0 0 0 0\n")

    def scope(self, name, usage_usec, anon, file, pids):
        d = self.app / name
        d.mkdir(parents=True)
        (d / "cpu.stat").write_text(f"usage_usec {usage_usec}\nuser_usec 1\nsystem_usec 1\n")
        (d / "memory.stat").write_text(f"anon {anon}\nfile {file}\nkernel 0\nshmem 0\n")
        (d / "memory.current").write_text(f"{anon + file}\n")
        (d / "pids.current").write_text(f"{pids}\n")
        self.scopes[name] = usage_usec
        return d

    def tick(self, busy, total, usage=None):
        self.busy += busy
        self.total += total
        self.write_stat()
        for name, add in (usage or {}).items():
            self.scopes[name] += add
            (self.app / name / "cpu.stat").write_text(f"usage_usec {self.scopes[name]}\n")


class CollectTest(unittest.TestCase):
    def setUp(self):
        self.sys = FakeSystem()
        stats.os.cpu_count = lambda: 4
        self.addCleanup(setattr, stats.os, "cpu_count", __import__("os").cpu_count)

    def collect(self, sessions, on_sleep=lambda: None):
        times = iter([100.0, 100.5])
        return stats.collect(sessions, proc=self.sys.proc, cgroup_root=self.sys.cgroup,
                             disk_path=self.sys.proc, sleep=lambda s: on_sleep(),
                             clock=lambda: 2_000_000_000.0, monotonic=lambda: next(times))

    def test_host_figures(self):
        out = self.collect({}, on_sleep=lambda: self.sys.tick(busy=250, total=1000))
        h = out["host"]
        self.assertEqual(25.0, h["cpuPercent"])
        self.assertEqual(4, h["cores"])
        self.assertEqual([0.52, 0.40, 0.31], h["load"])
        self.assertEqual(32000000 * 1024, h["memTotalBytes"])
        self.assertEqual(24000000 * 1024, h["memAvailableBytes"])
        self.assertEqual((8000000 * 1024, 7000000 * 1024), (h["swapTotalBytes"], h["swapFreeBytes"]))
        self.assertGreater(h["diskTotalBytes"], 0)
        self.assertEqual(90061, h["uptimeSeconds"])
        self.assertEqual(int(2_000_000_000 - 90061.5), h["bootTime"])
        self.assertEqual([], out["sessions"])

    def test_each_running_session_its_cpu_memory_processes_and_age(self):
        self.sys.scope("claude-rc-myproject-1999990000.scope", 5_000_000, 2 * GB, 3 * GB, 44)
        self.sys.scope("claude-rc-myproject-old-1999000000.scope", 0, GB, 0, 3)  # another folder's name prefix
        self.sys.scope("claude-rc-other-1999999000.scope", 0, GB // 2, 0, 7)
        # Half a second, 4 cores = 2 s of CPU; myproject used 0.5 s of it (25 %), other none.
        tick = {"claude-rc-myproject-1999990000.scope": 500_000}
        out = self.collect({"myproject": "claude-rc-myproject", "other": "claude-rc-other", "idle": "claude-rc-idle"},
                           on_sleep=lambda: self.sys.tick(busy=500, total=1000, usage=tick))
        by = {s["name"]: s for s in out["sessions"]}
        self.assertEqual({"myproject", "other"}, set(by))  # "idle" has no scope: not running
        p = by["myproject"]
        self.assertEqual(25.0, p["cpuPercent"])
        self.assertEqual(2 * GB, p["memoryBytes"])  # page cache is reported apart, not as used
        self.assertEqual(3 * GB, p["cacheBytes"])
        self.assertEqual(44, p["processes"])
        self.assertEqual(1999990000, p["startedAt"])
        self.assertEqual(10000, p["ageSeconds"])
        self.assertEqual(0.0, by["other"]["cpuPercent"])
        self.assertEqual(1000, by["other"]["ageSeconds"])

    def test_restarted_session_uses_its_newest_scope(self):
        self.sys.scope("claude-rc-myproject-1999000000.scope", 0, GB, 0, 1)
        self.sys.scope("claude-rc-myproject-1999999900.scope", 0, GB, 0, 1)
        out = self.collect({"myproject": "claude-rc-myproject"})
        self.assertEqual(100, out["sessions"][0]["ageSeconds"])

    def test_missing_files_degrade_to_unknowns_not_errors(self):
        empty = Path(tempfile.mkdtemp())
        out = stats.collect({"myproject": "claude-rc-myproject"}, proc=empty, cgroup_root=empty,
                            disk_path=empty / "nope", sleep=lambda s: None)
        self.assertIsNone(out["host"]["cpuPercent"])
        self.assertIsNone(out["host"]["uptimeSeconds"])
        self.assertEqual(0, out["host"]["memTotalBytes"])
        self.assertEqual([], out["sessions"])


if __name__ == "__main__":
    unittest.main()
