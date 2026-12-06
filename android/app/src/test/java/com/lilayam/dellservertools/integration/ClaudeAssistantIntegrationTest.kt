package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.AssistantConnections
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.ClaudeConnection
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.ConnectionState
import com.lilayam.dellservertools.testing.FakeClaudeHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The Home assistant, quick questions and the connections view against the fake agent. */
class ClaudeAssistantIntegrationTest {
    private lateinit var agent: FakeClaudeHost
    private lateinit var client: ClaudeHostClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @BeforeEach
    fun setUp() {
        agent = FakeClaudeHost().apply { hasChat = true; hasSessions = true; assistant.enabled = true }
        val secret = ClaudeSigner.newSecret()
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        client = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        agent.close()
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @Test
    fun `an older agent has neither`() {
        assertTrue(client.info().hasAssistant && client.info().hasQuickQuestion)
        agent.assistant.enabled = false
        assertFalse(client.info().hasAssistant || client.info().hasQuickQuestion)
        assertThrows<ClaudeApiException> { client.assistant() }
    }

    @Test
    fun `Home reopens its chat and every quick question is a new one`() {
        val home = client.startChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last)
        assertEquals(home.id, client.startChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last).id)
        val quick = client.startChat(ClaudeAssistant.QUICK_FOLDER, ChatTarget.New)
        assertNotEquals(quick.id, client.startChat(ClaudeAssistant.QUICK_FOLDER, ChatTarget.New).id)
        assertEquals(listOf(home.id), client.sessions(ClaudeAssistant.HOME_FOLDER).map { it.chat })
        agent.assistant.error = "~/assistant is a file; Home needs a folder there."
        val e = assertThrows<ClaudeApiException> { client.startChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last) }
        assertEquals("assistant_unavailable", e.code)
        assertEquals("~/assistant is a file; Home needs a folder there.", e.userMessage())
    }

    @Test
    fun `the connections view refreshes until every server has started or failed`() {
        agent.assistant.connections += Triple("calendar", "starting", null)
        val view = AssistantConnections(scope, pollMs = 20) { client }
        view.show()
        waitFor("the first answer") { view.state.value.status?.connections == listOf(ClaudeConnection("calendar", ConnectionState.STARTING, null)) }
        agent.assistant.connections[0] = Triple("calendar", "failed", "It took too long to start.")
        val failed = ClaudeConnection("calendar", ConnectionState.FAILED, "It took too long to start.")
        waitFor("the failure") { view.state.value.status?.connections == listOf(failed) }
        val reads = agent.assistant.reads
        Thread.sleep(150)
        assertEquals(reads, agent.assistant.reads)
        view.hide()
        assertFalse(view.state.value.open)
        assertNull(view.state.value.status)
    }

    @Test
    fun `no connections, a broken file and an unreachable PC`() {
        val view = AssistantConnections(scope) { client }
        view.show()
        waitFor("an answer") { view.state.value.empty }
        agent.assistant.connectionsError = "connections.json isn't valid JSON (line 4), so no connections are loaded."
        view.show()
        waitFor("the file error") { view.state.value.status?.connectionsError != null }
        assertFalse(view.state.value.empty)
        agent.close()
        view.show()
        waitFor("the network error") { view.state.value.error == "Couldn't reach the PC." }
    }

    @Test
    fun `an empty answer counts as a lost connection, which the chat retries`() {
        agent.hasSessionState = true
        agent.liveStateAnswer = 200 to ""
        assertThrows<java.io.IOException> { client.sessionsState() }
    }

    @Test
    fun `the reserved folders have names of their own`() {
        assertEquals(listOf("Home", "Quick question", "myproject"),
            listOf(ClaudeAssistant.HOME_FOLDER, ClaudeAssistant.QUICK_FOLDER, "myproject").map(ClaudeAssistant::title))
        assertEquals("~/repos/myproject", ClaudeAssistant.place("myproject"))
        assertNull(ClaudeAssistant.emptyHint("myproject"))
        assertFalse(ClaudeAssistant.isOneOff(ClaudeAssistant.HOME_FOLDER))
    }
}
