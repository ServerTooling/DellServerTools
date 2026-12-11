package com.lilayam.dellservertools.core.logs

import com.lilayam.dellservertools.core.MemoryTextStore
import java.io.IOException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LokiTest {
    private val ok = LokiSettings("https://logs.example.org", "123456", "glc_x")

    private fun spoolWith(n: Int) = LogSpool(MemoryTextStore()).apply {
        (1..n).forEach { append(LogEntry(it.toLong(), if (it % 2 == 0) LogLevel.ERROR else LogLevel.INFO, "src", "line $it")) }
    }

    @Test
    fun `settings are checked like the agent checks them`() {
        assertNull(LokiSettings.problem("https://logs-prod-000.grafana.net", "123456", "glc_abc"))
        assertNull(LokiSettings.problem("http://127.0.0.1:3100", "", "token"))
        assertNotNull(LokiSettings.problem("http://logs.example.org", "1", "t"))
        assertNotNull(LokiSettings.problem("https://u:p@logs.example.org", "1", "t"))
        assertNotNull(LokiSettings.problem("https://logs.example.org?x=1", "1", "t"))
        assertNotNull(LokiSettings.problem("not a url", "1", "t"))
        assertNotNull(LokiSettings.problem("https://logs.example.org", "a b", "t"))
        assertNotNull(LokiSettings.problem("https://logs.example.org", "1", ""))
        assertNotNull(LokiSettings.problem("https://logs.example.org", "1", "has space"))
        assertEquals("https://logs.example.org", LokiSettings.normalized(" https://logs.example.org/ ", " 1 ", " t ").url)
    }

    @Test
    fun `the payload has one stream per level with the app's labels`() {
        val body = JSONObject(LokiPush.payload(spoolWith(3).peek(10), "Pixel 8"))
        val streams = body.getJSONArray("streams")
        assertEquals(2, streams.length())
        val info = (0 until 2).map { streams.getJSONObject(it) }.first { it.getJSONObject("stream").getString("level") == "info" }
        assertEquals("dellservertools-app", info.getJSONObject("stream").getString("service"))
        assertEquals("Pixel 8", info.getJSONObject("stream").getString("host"))
        assertEquals("1", info.getJSONArray("values").getJSONArray(0).getString(0))
        assertEquals("[src] line 1", info.getJSONArray("values").getJSONArray(0).getString(1))
    }

    @Test
    fun `accepted lines leave the spool, in batches`() {
        val spool = spoolWith(LogShipper.BATCH + 5)
        var calls = 0
        val r = LogShipper(spool, "h") { _, _ -> calls++; 204 }.shipOnce(ok)
        assertEquals(LogShipper.BATCH + 5, r.sent)
        assertEquals(0, r.waiting)
        assertNull(r.error)
        assertEquals(2, calls)
    }

    @Test
    fun `an outage keeps the lines, a refusal drops them so shipping can't stall`() {
        val spool = spoolWith(3)
        val down = LogShipper(spool, "h") { _, _ -> 503 }.shipOnce(ok)
        assertEquals(3, down.waiting)
        assertEquals("Loki did not answer (503).", down.error)
        val gone = LogShipper(spool, "h") { _, _ -> throw IOException("no route") }.shipOnce(ok)
        assertEquals(3, gone.waiting)
        assertEquals("Loki could not be reached.", gone.error)
        val refused = LogShipper(spool, "h") { _, _ -> 401 }.shipOnce(ok)
        assertEquals(0, refused.waiting)
        assertEquals("Loki refused the user or token (401).", refused.error)
    }

    @Test
    fun `nothing is sent until Loki is set up`() {
        val spool = spoolWith(2)
        val r = LogShipper(spool, "h") { _, _ -> error("must not send") }.shipOnce(LokiSettings("", "", ""))
        assertEquals(2, r.waiting)
        assertNull(r.error)
    }
}
