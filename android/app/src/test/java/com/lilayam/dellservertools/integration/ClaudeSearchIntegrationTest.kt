package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSearchJson
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.MemoryType
import com.lilayam.dellservertools.core.claude.SearchRules
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** `GET search` of [ClaudeHostClient] against the fake agent: the exact request, parsing, gating and the notice. */
class ClaudeSearchIntegrationTest {
    private lateinit var agent: FakeClaudeHost
    private val secret = ClaudeSigner.newSecret()

    @BeforeEach
    fun setUp() {
        agent = FakeClaudeHost().apply { hasSearch = true }
    }

    @AfterEach
    fun tearDown() = agent.close()

    private fun client(): ClaudeHostClient {
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        agent.server.takeRequest()
        return ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
    }

    @Test
    fun `search is signed, encodes the query and parses both sources`() {
        agent.searchResponder = {
            JSONObject().put("chats", JSONArray().put(JSONObject().put("folder", "myproject").put("session", "s1")
                .put("title", "Plan").put("updated", 5).put("snippets", JSONArray().put("a quokka plan"))))
                .put("notes", JSONArray().put(JSONObject().put("name", "tea").put("description", "Green")
                    .put("type", "user").put("updated", 6).put("snippet", "no sugar")))
                .put("partial", true).put("reason", "time").put("scannedFiles", 3)
        }
        val c = client()
        assertTrue(c.info().hasSearch)
        agent.server.takeRequest()
        val r = c.search("a&b c")
        val req = agent.server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/api/v1/search?q=a%26b%20c", req.path)
        assertTrue(req.getHeader("X-CC-Signature")!!.isNotEmpty())
        assertEquals(listOf("a&b c"), agent.searchQueries)
        assertEquals("myproject", r.chats.single().folder)
        assertEquals(listOf("a quokka plan"), r.chats.single().snippets)
        assertEquals(MemoryType.USER, r.notes.single().type)
        assertTrue(r.partial)
        assertTrue(r.partialNotice()!!.contains("not checked"))
    }

    @Test
    fun `info hides search from an older agent`() {
        agent.hasSearch = false
        assertFalse(client().info().hasSearch)
    }

    @Test
    fun `an empty complete answer has no notice`() {
        val r = ClaudeSearchJson.results(JSONObject("""{"chats":[],"notes":[],"partial":false,"reason":null}"""))
        assertTrue(r.isEmpty)
        assertNull(r.partialNotice())
    }

    @Test
    fun `query rules match the agent's`() {
        assertNull(SearchRules.clean("a"))
        assertNull(SearchRules.clean("x".repeat(101)))
        assertEquals("a b", SearchRules.clean("  a \n b "))
    }
}
