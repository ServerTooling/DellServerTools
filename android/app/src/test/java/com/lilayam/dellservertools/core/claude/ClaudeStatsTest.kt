package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The agent's GET /api/v1/stats as linux-agent/API.md documents it, and how the Deck shows it. */
class ClaudeStatsTest {
    private val gib = 1L shl 30

    private fun stats(available: Long, vararg sessionMemory: Long) = ClaudeStats(
        ClaudeHostStats(10.0, 8, emptyList(), 32 * gib, available, 0, 0, "~/repos", 100 * gib, 25 * gib, 60, 1),
        sessionMemory.mapIndexed { i, m -> ClaudeSessionStats("s$i", 1.0, m, 0, 10, 0, 60) },
        0,
    )

    @Test
    fun `parses the agent's stats, with unknowns as null`() {
        val s = ClaudeStatsJson.stats(JSONObject("""
            {"host": {"cpuPercent": 3.2, "cores": 32, "load": [0.52, 0.40, 0.31],
                      "memTotalBytes": 46963892224, "memAvailableBytes": 37369253888,
                      "swapTotalBytes": 8589930496, "swapFreeBytes": 8589594624,
                      "diskPath": "~/repos", "diskTotalBytes": 982240026624, "diskFreeBytes": 883029450752,
                      "uptimeSeconds": 46657, "bootTime": 1700000000},
             "sessions": [{"name": "myproject", "cpuPercent": null, "memoryBytes": 1462419456, "cacheBytes": 3308204032,
                           "processes": 42, "startedAt": 1700000500, "ageSeconds": 46389}],
             "folders": [{"name": "myproject", "sizeBytes": 10737418240, "worktreesBytes": 1073741824, "measuredAt": 1700046600,
                          "worktrees": [{"path": ".claude/worktrees/agent-1", "branch": "fix-186", "sizeBytes": 1073741824, "prunable": false},
                                        {"path": "~/wt-old", "branch": null, "sizeBytes": 0, "prunable": true}]}],
             "sampledAt": 1700046657}
        """.trimIndent()))
        val d = s.disk("myproject")!!
        assertEquals(10 * gib, d.sizeBytes)
        assertEquals(listOf("fix-186", null), d.worktrees.map { it.branch })
        assertEquals(listOf(false, true), d.worktrees.map { it.prunable })
        assertEquals("Disk 10 GB · 2 worktrees 1.0 GB · 1 prunable", ClaudeStatsFormat.disk(d))
        assertEquals("fix-186 · 1.0 GB · .claude/worktrees/agent-1", ClaudeStatsFormat.worktree(d.worktrees[0]))
        assertEquals("(detached) · gone · ~/wt-old", ClaudeStatsFormat.worktree(d.worktrees[1]))
        assertNull(s.disk("other"))
        assertEquals(3.2, s.host.cpuPercent)
        assertEquals(listOf(0.52, 0.40, 0.31), s.host.load)
        assertEquals(46963892224 - 37369253888, s.host.memUsedBytes)
        assertEquals(8589930496 - 8589594624, s.host.swapUsedBytes)
        assertEquals("~/repos", s.host.diskPath)
        assertEquals(46657L, s.host.uptimeSeconds)
        val p = s.session("myproject")!!
        assertNull(p.cpuPercent)
        assertEquals(42, p.processes)
        assertEquals(46389L, p.ageSeconds)
        assertNull(s.session("other"))

        val bare = ClaudeStatsJson.stats(JSONObject("""{"host": {"cpuPercent": null, "uptimeSeconds": null}, "sessions": []}"""))
        assertNull(bare.host.cpuPercent)
        assertNull(bare.host.uptimeSeconds)
        assertEquals(0f, bare.host.memFraction)
    }

    @Test
    fun `headroom is how many more average sessions fit in 80 percent of available memory`() {
        // 2 GiB and 4 GiB average 3 GiB; 80 % of 24 GiB is 19.2 GiB: 6 more.
        assertEquals(6, stats(24 * gib, 2 * gib, 4 * gib).headroom)
        assertEquals(3 * gib, stats(24 * gib, 2 * gib, 4 * gib).averageSessionMemory)
        assertEquals(0, stats(gib, 4 * gib).headroom)
        assertNull(stats(24 * gib).headroom)  // nothing running to average
        assertNull(stats(24 * gib, 0).headroom)
    }

    @Test
    fun `meters turn amber at 70 percent and red at 90`() {
        assertEquals(Pressure.OK, Pressure.of(0.69f))
        assertEquals(Pressure.HIGH, Pressure.of(0.7f))
        assertEquals(Pressure.CRITICAL, Pressure.of(0.9f))
        assertEquals(0.25f, stats(24 * gib).host.memFraction)
        assertEquals(0.75f, stats(24 * gib).host.diskFraction)
    }

    @Test
    fun `worktrees are flagged for cleanup when many, big or stale`() {
        fun disk(count: Int, each: Long, prunable: Boolean = false) = ClaudeFolderDisk(
            "a", 0, count * each, List(count) { ClaudeWorktree("w$it", "b$it", each, prunable && it == 0) }, 0,
        )
        assertFalse(disk(4, gib).needsCleanup)
        assertTrue(disk(5, 1).needsCleanup)            // many
        assertTrue(disk(2, 3 * gib).needsCleanup)      // big: 6 GiB
        assertTrue(disk(1, 1, prunable = true).needsCleanup)
        assertEquals("Disk 0 B", ClaudeStatsFormat.disk(ClaudeFolderDisk("a", 0, 0, emptyList(), null)))
        assertEquals("Disk 1.0 GB · 1 worktree 1.0 GB", ClaudeStatsFormat.disk(ClaudeFolderDisk("a", gib, gib, listOf(ClaudeWorktree("w", "b", gib, false)), null)))
    }

    @Test
    fun formatting() {
        assertEquals("512 B", ClaudeStatsFormat.bytes(512))
        assertEquals("1.5 KB", ClaudeStatsFormat.bytes(1536))
        assertEquals("9.8 GB", ClaudeStatsFormat.bytes((9.8 * gib).toLong()))
        assertEquals("43 GB", ClaudeStatsFormat.bytes(46963892224))
        assertEquals("1d 1h", ClaudeStatsFormat.duration(90_061))
        assertEquals("2h 5m", ClaudeStatsFormat.duration(7_500))
        assertEquals("4m", ClaudeStatsFormat.duration(240))
        assertEquals("<1m", ClaudeStatsFormat.duration(30))
        assertEquals("0.3%", ClaudeStatsFormat.percent(0.3))
        assertEquals("12%", ClaudeStatsFormat.percent(12.5))
        assertEquals("–", ClaudeStatsFormat.percent(null))
        assertEquals(
            "CPU 0.3% · RAM 1.4 GB · 42 procs · up 12h 53m",
            ClaudeStatsFormat.session(ClaudeSessionStats("a", 0.3, (1.4 * gib).toLong(), 0, 42, 0, 46_380)),
        )
    }
}
