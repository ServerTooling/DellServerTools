package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.MemoryDraft
import com.lilayam.dellservertools.core.claude.MemoryType
import com.lilayam.dellservertools.desktop.waitFor
import com.lilayam.dellservertools.testing.FakeClaudeHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The memory controller and the usage refresh of the host controller, against FakeClaudeHost. */
class MemoryControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var agent: FakeClaudeHost
    private lateinit var client: ClaudeHostClient

    @BeforeTest
    fun setUp() {
        agent = FakeClaudeHost().apply { hasMemory = true; hasUsage = true; memory.holdOnly = "POST" }
        val secret = ClaudeSigner.newSecret()
        ClaudeHostClient.pair("127.0.0.1", agent.port, "WIN-test", secret, "123456")
        client = ClaudeHostClient("127.0.0.1", agent.port, "WIN-test", secret)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        agent.close()
    }

    private fun opened(): MemoryController {
        val c = MemoryController(scope)
        c.open(client)
        waitFor("list") { !c.state.value.loading }
        return c
    }

    @Test
    fun `lists, shows, edits, adds and deletes memories`() {
        agent.memory.seed("tea-preference", "Prefers green tea", "user", "No sugar.")
        val c = opened()
        assertEquals(listOf("tea-preference"), c.state.value.memories.map { it.name })

        c.show("tea-preference")
        waitFor("body") { c.state.value.current?.body == "No sugar." }
        assertEquals(MemoryPane.Detail("tea-preference"), c.state.value.pane)

        c.edit("tea-preference")
        c.save(MemoryDraft("tea-preference", "Prefers oolong", MemoryType.USER, "Hot."), isNew = false)
        waitFor("saved") { agent.memory.entries.getValue("tea-preference").description == "Prefers oolong" }
        waitFor("detail") { !c.state.value.busy && c.state.value.pane == MemoryPane.Detail("tea-preference") }
        assertEquals("Hot.", c.state.value.current?.body)

        c.edit(null)
        c.save(MemoryDraft("coffee", "Dislikes coffee", MemoryType.FEEDBACK, "Bitter."), isNew = true)
        waitFor("added") { agent.memory.entries.containsKey("coffee") }
        waitFor("sorted") { c.state.value.memories.map { it.name } == listOf("coffee", "tea-preference") }

        c.delete("coffee")
        waitFor("deleted") { !agent.memory.entries.containsKey("coffee") && c.state.value.pane == MemoryPane.Browse }
        assertEquals(listOf("tea-preference"), c.state.value.memories.map { it.name })
        assertTrue(agent.refused.isEmpty())
    }

    @Test
    fun `a taken name is a 409 and a bad name never leaves the computer`() {
        agent.memory.seed("tea", "d")
        val c = opened()
        val calls = agent.memory.calls.size
        c.save(MemoryDraft("Bad Name", "d", MemoryType.USER, ""), isNew = true)
        assertTrue(c.state.value.actionError!!.startsWith("Use lowercase"), c.state.value.actionError)
        assertEquals(calls, agent.memory.calls.size)

        c.save(MemoryDraft("tea", "d", MemoryType.USER, ""), isNew = true)
        waitFor("409") { c.state.value.actionError?.contains("already exists") == true }
        assertFalse(c.state.value.busy)
    }

    @Test
    fun `a memory deleted elsewhere is reported and the list refreshes`() {
        agent.memory.seed("tea", "d")
        val c = opened()
        agent.memory.entries.remove("tea")
        c.show("tea")
        waitFor("404") { c.state.value.actionError?.contains("gone") == true }
        waitFor("refreshed") { c.state.value.memories.isEmpty() }
    }

    @Test
    fun `back goes from an edit to the memory, then to the list`() {
        agent.memory.seed("tea", "d")
        val c = opened()
        c.show("tea")
        waitFor("current") { c.state.value.current != null }
        c.edit("tea")
        assertTrue(c.back())
        assertEquals(MemoryPane.Detail("tea"), c.state.value.pane)
        assertTrue(c.back())
        assertEquals(MemoryPane.Browse, c.state.value.pane)
        assertFalse(c.back())
    }

    @Test
    fun `capture saves the text as a reference memory and reports its name`() {
        val c = opened()
        c.capture(client, "Buy oat milk")
        waitFor("saved") { c.state.value.capture is CaptureStatus.Saved }
        assertEquals(CaptureStatus.Saved("buy-oat-milk"), c.state.value.capture)
        assertEquals("reference", agent.memory.entries.getValue("buy-oat-milk").type)
        c.clearCapture()
        assertEquals(CaptureStatus.Idle, c.state.value.capture)
    }

    @Test
    fun `a capture cancelled while it saves leaves no stale result, nor in the next capture`() {
        val c = opened()
        val first = java.util.concurrent.CountDownLatch(1)
        agent.memory.hold = first
        c.capture(client, "Buy oat milk")
        waitFor("first capture at the PC") { agent.memory.calls.any { it.startsWith("POST") } }
        agent.memory.hold = null
        c.clearCapture()
        assertEquals(CaptureStatus.Idle, c.state.value.capture)

        // The dialog opens again and saves something else, which answers first.
        c.capture(client, "Water the plants")
        waitFor("second saved") { c.state.value.capture is CaptureStatus.Saved }
        first.countDown()
        waitFor("first written") { agent.memory.entries.containsKey("buy-oat-milk") }
        Thread.sleep(300)
        assertEquals(CaptureStatus.Saved("water-the-plants"), c.state.value.capture)

        // Cancelled with nothing after it: the late reply must not show when the dialog opens next.
        c.clearCapture()
        val third = java.util.concurrent.CountDownLatch(1)
        agent.memory.hold = third
        c.capture(client, "Call the plumber")
        waitFor("third capture at the PC") { agent.memory.calls.count { it.startsWith("POST") } == 3 }
        agent.memory.hold = null
        c.clearCapture()
        third.countDown()
        waitFor("third written") { agent.memory.entries.containsKey("call-the-plumber") }
        Thread.sleep(300)
        assertEquals(CaptureStatus.Idle, c.state.value.capture)
    }

    @Test
    fun `reopening while a save and the list are in flight leaves nothing stuck`() {
        agent.memory.seed("tea", "d")
        val c = opened()
        val slow = java.util.concurrent.CountDownLatch(1)
        agent.memory.holdOnly = null
        agent.memory.hold = slow
        c.edit(null)
        c.save(MemoryDraft("coffee", "Dislikes coffee", MemoryType.FEEDBACK, ""), isNew = true)
        c.reload()
        waitFor("both at the PC") { agent.memory.calls.count { it == "POST /api/v1/memory" } == 1 && agent.memory.calls.size >= 3 }
        assertTrue(c.state.value.busy && c.state.value.loading)
        agent.memory.hold = null

        c.open(client)
        waitFor("reopened list") { !c.state.value.loading && c.state.value.memories.isNotEmpty() }
        slow.countDown()
        waitFor("old save written") { agent.memory.entries.containsKey("coffee") }
        Thread.sleep(300)
        val s = c.state.value
        assertFalse(s.busy)
        assertFalse(s.loading)
        // The old save's reply belongs to the closed screen: it doesn't move the reopened one off the list.
        assertEquals(MemoryPane.Browse, s.pane)
    }

    @Test
    fun `capture of an agent without memory fails with a plain message`() {
        agent.hasMemory = false
        val c = MemoryController(scope)
        c.capture(client, "x")
        waitFor("failed") { c.state.value.capture is CaptureStatus.Failed }
        assertTrue((c.state.value.capture as CaptureStatus.Failed).message.contains("Update the agent"))
    }

    @Test
    fun `the host controller reads usage, and an older agent leaves it empty`() {
        val host = ClaudeHostController(scope)
        host.open(client)
        waitFor("usage") { host.state.value.usage != null && host.state.value.info != null }
        assertEquals(934_120, host.state.value.usage!!.fiveHour.tokens.total)
        assertTrue(host.state.value.info!!.hasMemory)

        agent.hasUsage = false
        agent.hasMemory = false
        val old = ClaudeHostController(scope)
        old.open(client)
        waitFor("info") { old.state.value.info != null }
        Thread.sleep(300)
        assertNull(old.state.value.usage)
        assertFalse(old.state.value.info!!.hasMemory)
    }
}
