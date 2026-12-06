package com.lilayam.dellservertools.core.proxmox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RunnerAlertsTest {
    private fun status(pending: List<String> = emptyList(), warnings: List<String> = emptyList()) =
        RunnersStatus("build-1", "pve1", 4, listOf(RunnerRow(7, "gh-7", "running", "default", "example-org", "1m")), pending, "local", warnings)

    private fun failure(key: String) = RunnerFailure(key, "t", "x")

    @Test
    fun `only a failed runner service in the cleanup plan is a runner failure`() {
        val f = RunnerFailures.from(status(pending = listOf("7 (runner service failed)", "8 (runner service inactive)",
            "9 (older than max_lifetime 1h0m0s)", "garbage", "10 (kept for reuse past its time)")))
        assertEquals(listOf("runner:7"), f.map { it.key })
        assertEquals("gh-7 on pve1: its service failed.", f.single().text)
    }

    @Test
    fun `warnings become failures keyed by their text, blanks ignored`() {
        val f = RunnerFailures.from(status(warnings = listOf("no gateway", "  ")))
        assertEquals(listOf("warning:no gateway"), f.map { it.key })
    }

    @Test
    fun `the same failure does not alert twice, a new one does`() {
        val a = RunnerAlerts.decide(RunnerAlertMemory(), RunnerCheck.Found(listOf(failure("a"))))
        assertEquals(listOf("a"), a.notify.map { it.key })
        val b = RunnerAlerts.decide(a.memory, RunnerCheck.Found(listOf(failure("a"), failure("b"))))
        assertEquals(listOf("b"), b.notify.map { it.key })
        assertEquals(setOf("a", "b"), b.memory.alerted)
    }

    @Test
    fun `an inconclusive poll keeps the memory so a flapping network never re-alerts`() {
        val a = RunnerAlerts.decide(RunnerAlertMemory(), RunnerCheck.Found(listOf(failure("a"))))
        val gap = RunnerAlerts.decide(a.memory, RunnerCheck.Inconclusive)
        assertTrue(gap.notify.isEmpty())
        assertEquals(a.memory, gap.memory)
        assertTrue(RunnerAlerts.decide(gap.memory, RunnerCheck.Found(listOf(failure("a")))).notify.isEmpty())
    }

    @Test
    fun `a failure that cleared alerts again when it returns`() {
        val a = RunnerAlerts.decide(RunnerAlertMemory(), RunnerCheck.Found(listOf(failure("a"))))
        val cleared = RunnerAlerts.decide(a.memory, RunnerCheck.Found(emptyList()))
        assertTrue(cleared.memory.alerted.isEmpty())
        assertEquals(1, RunnerAlerts.decide(cleared.memory, RunnerCheck.Found(listOf(failure("a")))).notify.size)
    }

    @Test
    fun `summary is one line for one failure and a count for several`() {
        assertNull(RunnerAlerts.summary(emptyList()))
        assertEquals("t" to "x", RunnerAlerts.summary(listOf(failure("a"))))
        assertEquals("2 runner problems", RunnerAlerts.summary(listOf(failure("a"), failure("b")))!!.first)
    }

    @Test
    fun `the watch list round-trips and ignores garbage`() {
        val w = RunnerWatch().watch("p1").with("p2", RunnerAlertMemory(setOf("runner:1")))
        val back = RunnerWatch.fromJson(w.toJson().toString())
        assertEquals(w, back)
        assertTrue(back.watching("p1"))
        assertFalse(back.forget("p1").watching("p1"))
        assertEquals(RunnerWatch(), RunnerWatch.fromJson("not json"))
        assertEquals(RunnerWatch(), RunnerWatch.fromJson(null))
    }
}
