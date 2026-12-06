package com.lilayam.dellservertools.core.claude

import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ClaudeUsageTest {
    private val now = 1_700_046_657L

    private val json = JSONObject(
        """
        {"estimate": true, "measured": true, "partial": false,
         "fiveHour": {"tokens": {"input": 120, "output": 4000, "cacheRead": 900000, "cacheCreation": 30000, "total": 934120},
                      "startedAt": 1700040000, "resetsAt": 1700058000, "active": true},
         "sevenDay": {"tokens": {"input": 0, "output": 0, "cacheRead": 0, "cacheCreation": 0, "total": 0},
                      "startedAt": 1699442000, "resetsAt": null},
         "sessions": [{"session": "0123456789abcdef", "folder": "myproject", "sevenDayTokens": 934120,
                       "fiveHourTokens": 934120, "lastAt": 1700046000}],
         "folders": [{"name": "myproject", "sevenDayTokens": 934120, "fiveHourTokens": 934120, "lastAt": 1700046000},
                     {"name": "other", "sevenDayTokens": 100, "fiveHourTokens": 0, "lastAt": null}],
         "sampledAt": 1700046657}
        """,
    )

    @Test
    fun `parses the agent's answer`() {
        val u = ClaudeUsageJson.usage(json)
        assertTrue(u.measured)
        assertEquals(934_120, u.fiveHour.tokens.total)
        assertEquals(900_000, u.fiveHour.tokens.cacheRead)
        assertEquals(1_700_058_000L, u.fiveHour.resetsAt)
        assertTrue(u.fiveHour.active)
        assertNull(u.sevenDay.resetsAt)
        assertEquals("0123456789abcdef", u.sessions.single().session)
        assertEquals("myproject", u.sessions.single().folder)
        assertEquals(listOf("myproject", "other"), u.folders.map { it.folder })
        assertNull(u.folders[1].lastAt)
        assertNull(u.folders[0].session)
        assertEquals(now, u.sampledAt)
    }

    @Test
    fun `an inactive window has no times and zero tokens`() {
        val u = ClaudeUsageJson.usage(
            JSONObject("""{"measured":true,"fiveHour":{"tokens":{"total":0},"startedAt":null,"resetsAt":null,"active":false},"sevenDay":{},"sampledAt":5}"""),
        )
        assertEquals(false, u.fiveHour.active)
        assertNull(u.fiveHour.startedAt)
        assertEquals(emptyList<UsageShare>(), u.folders)
    }

    @Test
    fun `token counts are short`() {
        assertEquals("0", ClaudeUsageFormat.tokens(0))
        assertEquals("999", ClaudeUsageFormat.tokens(999))
        assertEquals("1K", ClaudeUsageFormat.tokens(1_000))
        assertEquals("12.3K", ClaudeUsageFormat.tokens(12_340))
        assertEquals("934K", ClaudeUsageFormat.tokens(934_120))
        assertEquals("1.2M", ClaudeUsageFormat.tokens(1_234_567))
        assertEquals("3.4B", ClaudeUsageFormat.tokens(3_400_000_000))
    }

    @Test
    fun `time left reads as the biggest two units`() {
        assertEquals("under a minute", ClaudeUsageFormat.remaining(30))
        assertEquals("under a minute", ClaudeUsageFormat.remaining(-100))
        assertEquals("12m", ClaudeUsageFormat.remaining(12 * 60 + 5))
        assertEquals("3h 20m", ClaudeUsageFormat.remaining(3 * 3600 + 20 * 60))
        assertEquals("2d 3h", ClaudeUsageFormat.remaining(2 * 86_400 + 3 * 3600 + 59 * 60))
    }

    @Test
    fun `elapsed is how far through the window it is`() {
        val five = ClaudeUsageFormat.FIVE_HOURS
        assertEquals(0.5f, ClaudeUsageFormat.elapsed(1000 + five / 2, 1000, five), 0.001f)
        assertEquals(1f, ClaudeUsageFormat.elapsed(900, 1000, five))
        assertEquals(0f, ClaudeUsageFormat.elapsed(1000 + 2 * five, 1000, five))
        assertEquals(0f, ClaudeUsageFormat.elapsed(null, 1000, five))
    }

    @Test
    fun `the gauges show tokens, parts and the reset time`() {
        val g = ClaudeUsageFormat.gauges(ClaudeUsageJson.usage(json), ZoneOffset.UTC)
        assertEquals(listOf("5-hour", "7-day"), g.map { it.title })
        val five = g[0]
        assertEquals("934K tokens", five.headline)
        assertEquals("in 120 · out 4K · cache read 900K · cache write 30K", five.parts)
        // 1700058000 - 1700046657 = 11343 s = 3h 9m; 1700058000 is 14:20 UTC.
        assertEquals("Resets in 3h 9m (14:20)", five.reset)
        assertEquals(1f - 11_343f / 18_000f, five.elapsed, 0.001f)
        val seven = g[1]
        assertEquals("0 tokens", seven.headline)
        assertNull(seven.parts)
        assertEquals("No reset pending", seven.reset)
    }

    @Test
    fun `no active five hour window says so`() {
        val u = ClaudeUsageJson.usage(JSONObject("""{"measured":true,"fiveHour":{"active":false},"sevenDay":{},"sampledAt":5}"""))
        val five = ClaudeUsageFormat.gauges(u, ZoneOffset.UTC)[0]
        assertEquals("No active window", five.headline)
        assertEquals(0f, five.elapsed)
        assertNull(five.parts)
    }

    @Test
    fun `the caveat tells how far to trust it`() {
        val u = ClaudeUsageJson.usage(json)
        assertTrue(ClaudeUsageFormat.caveat(u).startsWith("Estimate from this PC's transcripts"))
        assertTrue(ClaudeUsageFormat.caveat(u.copy(partial = true)).contains("Still counting"))
        assertTrue(ClaudeUsageFormat.caveat(u.copy(measured = false)).contains("no Claude transcripts"))
    }

    @Test
    fun `who spent it lists the top rows with their share of the biggest`() {
        val u = ClaudeUsageJson.usage(json)
        val folders = ClaudeUsageFormat.who(u, bySession = false)
        assertEquals(listOf("myproject", "other"), folders.map { it.label })
        assertEquals("7d 934K · 5h 934K", folders[0].text)
        assertEquals(1f, folders[0].share)
        assertEquals("7d 100 · 5h 0", folders[1].text)
        val sessions = ClaudeUsageFormat.who(u, bySession = true)
        assertEquals("myproject · 01234567", sessions.single().label)
        assertEquals(1, ClaudeUsageFormat.who(u, bySession = false, limit = 1).size)
    }
}
