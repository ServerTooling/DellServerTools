package com.lilayam.dellservertools.core.logs

import com.lilayam.dellservertools.core.MemoryTextStore
import java.io.IOException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AppLogTest {
    private var now = 1_765_400_000_000L
    private lateinit var spool: LogSpool

    @BeforeEach
    fun setUp() {
        spool = LogSpool(MemoryTextStore())
        AppLog.spool = spool
        AppLog.nowMillis = { now }
    }

    @AfterEach
    fun tearDown() = AppLog.reset()

    @Test
    fun `an error the user saw is kept with its cause, in nanoseconds`() {
        AppLog.shown("proxmox", "Timed out. Is the phone on the same network?", IOException("read timed out"))
        val e = spool.peek(10).single()
        assertEquals(LogLevel.ERROR, e.level)
        assertEquals("proxmox", e.source)
        assertEquals(now * 1_000_000, e.timeNanos)
        assertEquals("Timed out. Is the phone on the same network? | IOException: read timed out", e.message)
    }

    @Test
    fun `the same line is written once per ten minutes, so a poll can't flood the log`() {
        repeat(5) { AppLog.error("claude", "Can't reach the PC") }
        assertEquals(1, spool.size())
        now += AppLog.REPEAT_WINDOW_MS
        AppLog.error("claude", "Can't reach the PC")
        assertEquals(2, spool.size())
        AppLog.error("claude", "Something else")
        assertEquals(3, spool.size())
    }

    @Test
    fun `secrets and logins never reach the spool`() {
        AppLog.error("x", "owner@example.com sent PVEAPIToken=root@pam!app=1234-5678 with password=hunter2 and " +
            "Authorization: Bearer abcdefghijklmnop sig " + "ab".repeat(32))
        val m = spool.peek(1).single().message
        for (secret in listOf("owner@example.com", "1234-5678", "hunter2", "abcdefghijklmnop", "ab".repeat(32))) {
            assertFalse(m.contains(secret), "$secret in $m")
        }
        assertTrue(m.contains("<login>"))
        assertTrue(m.contains("PVEAPIToken=<redacted>"))
    }

    @Test
    fun `a crash keeps its stack trace`() {
        AppLog.crash("main", IllegalStateException("boom"))
        val m = spool.peek(1).single().message
        assertTrue(m.startsWith("Crash on thread main | IllegalStateException: boom"))
        assertTrue(m.contains("\n  at "))
        assertEquals("crash", spool.peek(1).single().source)
    }

    @Test
    fun `the spool keeps the newest lines when full and survives a restart`() {
        val store = MemoryTextStore()
        val small = LogSpool(store, max = 3)
        (1..5).forEach { small.append(LogEntry(it.toLong(), LogLevel.INFO, "s", "line $it")) }
        assertEquals(listOf("line 3", "line 4", "line 5"), LogSpool(store, max = 3).peek(10).map { it.message })
        small.drop(2)
        assertEquals(listOf("line 5"), small.peek(10).map { it.message })
    }

    @Test
    fun `nothing is recorded before the app sets a spool`() {
        AppLog.reset()
        AppLog.error("x", "lost")  // no crash either
        assertEquals(0, spool.size())
    }
}
