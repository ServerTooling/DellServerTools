package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.MemoryTextStore
import com.lilayam.dellservertools.core.logs.LogEntry
import com.lilayam.dellservertools.core.logs.LogLevel
import com.lilayam.dellservertools.core.logs.LogShipper
import com.lilayam.dellservertools.core.logs.LogSpool
import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.testing.FakeLoki
import java.util.Base64
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The app's pushes over real HTTP: path, basic or bearer auth, and what Loki's status means for the spool. */
class LokiPushIntegrationTest {
    private val loki = FakeLoki()

    @AfterEach
    fun tearDown() = loki.close()

    private fun spool() = LogSpool(MemoryTextStore()).apply {
        append(LogEntry(1_765_400_000_000_000_000, LogLevel.ERROR, "proxmox", "Timed out"))
    }

    @Test
    fun `basic auth with a user, and the lines arrive`() {
        val r = LogShipper(spool(), "Pixel 8").shipOnce(LokiSettings(loki.url, "123456", "glc_x"))
        assertEquals(1, r.sent)
        assertNull(r.error)
        val p = loki.pushes.single()
        assertEquals("/loki/api/v1/push", p.path)
        assertEquals("Basic " + Base64.getEncoder().encodeToString("123456:glc_x".toByteArray()), p.authorization)
        assertEquals(listOf("[proxmox] Timed out"), loki.lines())
    }

    @Test
    fun `bearer without a user, and a refusal is reported`() {
        loki.status = 403
        val s = spool()
        val r = LogShipper(s, "Pixel 8").shipOnce(LokiSettings(loki.url, "", "glc_x"))
        assertEquals("Bearer glc_x", loki.pushes.single().authorization)
        assertEquals("The token can't write logs (403).", r.error)
        assertEquals(0, s.size())
    }

    @Test
    fun `an unreachable Loki keeps the lines`() {
        val url = loki.url
        loki.close()
        val s = spool()
        val r = LogShipper(s, "Pixel 8").shipOnce(LokiSettings(url, "", "glc_x"))
        assertEquals("Loki could not be reached.", r.error)
        assertEquals(1, s.size())
    }
}
