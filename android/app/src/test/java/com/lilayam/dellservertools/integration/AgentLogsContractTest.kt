package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.testing.FakeLoki
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The agent's log shipping against the real agent and a fake Loki, so the client and linux-agent/API.md agree. */
class AgentLogsContractTest {
    private lateinit var agent: RealAgent
    private val loki = FakeLoki()

    @BeforeEach
    fun setUp() {
        agent = RealAgent()
    }

    @AfterEach
    fun tearDown() {
        if (::agent.isInitialized) agent.close()
        loki.close()
    }

    @Test
    fun `the app sets up the real agent, which sends its scrubbed journal at once`() {
        val c = agent.client
        assertTrue(c.info().hasLogs)
        assertFalse(c.logs().configured)

        val on = c.setLogs(LokiSettings(loki.url, "123456", "glc_contract"))
        assertTrue(on.configured)
        assertTrue(on.tokenSet)
        assertEquals("123456", on.user)
        assertNull(on.lastError)
        assertEquals(1, on.shipped)
        val stream = loki.pushes.single().body.getJSONArray("streams").getJSONObject(0)
        assertEquals("claude-rc", stream.getJSONObject("stream").getString("service"))
        assertEquals("claude-rc-web", stream.getJSONObject("stream").getString("unit"))
        assertEquals(listOf("agent up for <login>"), loki.lines())

        val e = assertThrows<ClaudeApiException> { c.setLogs(LokiSettings("http://logs.example.org", "", "glc_contract")) }
        assertEquals("bad_url", e.code)

        assertFalse(c.setLogs(null).configured)
        assertFalse(c.logs().configured)
    }
}
