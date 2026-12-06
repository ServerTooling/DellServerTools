package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.MemoryDraft
import com.lilayam.dellservertools.core.claude.MemoryType
import com.lilayam.dellservertools.core.claude.remember
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The memory and usage calls of [ClaudeHostClient] against the fake agent: exact requests, errors, gating. */
class ClaudeMemoryIntegrationTest {
    private lateinit var agent: FakeClaudeHost
    private val secret = ClaudeSigner.newSecret()

    @BeforeEach
    fun setUp() {
        agent = FakeClaudeHost().apply { hasMemory = true; hasUsage = true }
    }

    @AfterEach
    fun tearDown() = agent.close()

    private fun client(): ClaudeHostClient {
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        agent.server.takeRequest()
        return ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
    }

    @Test
    fun `info lists memory only when the agent has it`() {
        val c = client()
        assertTrue(c.info().hasMemory)
        agent.hasMemory = false
        assertFalse(c.info().hasMemory)
    }

    @Test
    fun `list, get, add, replace and delete send exactly what API md describes`() {
        val c = client()
        agent.memory.seed("tea-preference", "Prefers green tea", "user", "Likes it without sugar.")

        val list = c.memories()
        assertEquals(listOf("tea-preference"), list.map { it.name })
        assertNull(list.single().body)
        val get = agent.server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/api/v1/memory", get.path)
        assertTrue(get.getHeader("X-CC-Signature")!!.isNotEmpty())
        assertNull(get.getHeader("X-Requested-With"))

        assertEquals("Likes it without sugar.", c.memory("tea-preference").body)
        assertEquals("/api/v1/memory?name=tea-preference", agent.server.takeRequest().path)

        val added = c.addMemory(MemoryDraft("coffee", "Dislikes\ncoffee", MemoryType.FEEDBACK, "Too bitter."))
        assertEquals("Dislikes coffee", added.description)
        val post = agent.server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/api/v1/memory", post.path)
        assertEquals("claude-rc-web", post.getHeader("X-Requested-With"))
        val sent = JSONObject(post.body.readUtf8())
        assertEquals(setOf("name", "description", "type", "body"), sent.keys().asSequence().toSet())
        assertEquals("coffee", sent.getString("name"))
        assertEquals("Dislikes coffee", sent.getString("description"))
        assertEquals("feedback", sent.getString("type"))
        assertEquals("Too bitter.", sent.getString("body"))

        val replaced = c.replaceMemory(MemoryDraft("coffee", "Likes decaf", MemoryType.USER, "Only decaf."))
        assertEquals("Only decaf.", replaced.body)
        val put = agent.server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("claude-rc-web", put.getHeader("X-Requested-With"))
        assertEquals("user", JSONObject(put.body.readUtf8()).getString("type"))

        c.deleteMemory("coffee")
        val del = agent.server.takeRequest()
        assertEquals("DELETE", del.method)
        // The query is part of the signed path, and DELETE carries the CSRF header like POST.
        assertEquals("/api/v1/memory?name=coffee", del.path)
        assertEquals("claude-rc-web", del.getHeader("X-Requested-With"))
        assertEquals(listOf("tea-preference"), c.memories().map { it.name })
        assertTrue(agent.refused.isEmpty())
    }

    @Test
    fun `adding a taken name is a 409 exists, and editing or deleting a missing one a 404`() {
        val c = client()
        agent.memory.seed("tea", "d")
        val exists = assertThrows<ClaudeApiException> { c.addMemory(MemoryDraft("tea", "d", MemoryType.USER, "")) }
        assertEquals(409, exists.httpStatus)
        assertEquals("exists", exists.code)
        val gone = assertThrows<ClaudeApiException> { c.replaceMemory(MemoryDraft("nope", "d", MemoryType.USER, "")) }
        assertEquals(404, gone.httpStatus)
        assertEquals("unknown_memory", gone.code)
        assertEquals("unknown_memory", assertThrows<ClaudeApiException> { c.deleteMemory("nope") }.code)
        assertEquals("unknown_memory", assertThrows<ClaudeApiException> { c.memory("nope") }.code)
    }

    @Test
    fun `the agent's own validation comes back as bad_request`() {
        val c = client()
        val bad = assertThrows<ClaudeApiException> { c.addMemory(MemoryDraft("Bad Name", "d", MemoryType.USER, "")) }
        assertEquals(400, bad.httpStatus)
        assertEquals("bad_request", bad.code)
    }

    @Test
    fun `an agent without memory answers 404 not_found`() {
        agent.hasMemory = false
        val e = assertThrows<ClaudeApiException> { client().memories() }
        assertEquals("not_found", e.code)
    }

    @Test
    fun `remember names a memory from the text and avoids taken names`() {
        val c = client()
        val first = c.remember("Buy oat milk")
        assertEquals("buy-oat-milk", first.name)
        val second = c.remember("Buy oat milk")
        assertEquals("buy-oat-milk-2", second.name)
        assertEquals("Buy oat milk", agent.memory.entries.getValue("buy-oat-milk-2").body)
        assertEquals("reference", agent.memory.entries.getValue("buy-oat-milk").type)
        assertThrows<IllegalArgumentException> { c.remember("   ") }
    }

    @Test
    fun `usage reads the windows and who spent it`() {
        val c = client()
        val u = c.usage()!!
        val req = agent.server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/api/v1/usage", req.path)
        assertEquals(934_120, u.fiveHour.tokens.total)
        assertEquals(listOf("myproject", "waiting-one"), u.folders.map { it.folder })
        assertEquals(2, u.sessions.size)
    }

    @Test
    fun `an agent without usage answers null`() {
        agent.hasUsage = false
        assertNull(client().usage())
    }
}
