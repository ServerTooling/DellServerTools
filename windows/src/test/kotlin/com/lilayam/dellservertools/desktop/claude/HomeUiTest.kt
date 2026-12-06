package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Control Deck's Home entry: the assistant chat, quick questions and the connections view. */
@OptIn(ExperimentalTestApi::class)
class HomeUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag to show") { onNodeWithTag(tag).assertIsDisplayed(); true }

    private fun ComposeUiTest.clickInDeck(tag: String) {
        pollUntil("deck item $tag") { onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag)); true }
        onNodeWithTag(tag).performClick()
    }

    private fun ComposeUiTest.pair(agent: FakeClaudeHost) {
        val s = Services.open(Files.createTempDirectory("dst-home").toFile())
        setContent { App(s) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        shows("claude-folders")
    }

    private fun ComposeUiTest.send(agent: FakeClaudeHost, text: String) {
        shows("chat-input")
        onNodeWithTag("chat-input").performTextInput(text)
        onNodeWithTag("chat-send").performClick()
        pollUntil("the message") { agent.chat.sent.any { it.text == text } }
        shows("msg-claude")
    }

    private fun agent() = FakeClaudeHost().apply {
        hasChat = true
        hasSessions = true
        hasMoveToRemoteControl = true
        assistant.enabled = true
    }

    @Test
    fun `Home opens the same chat again, and cannot move to Remote Control`() = runComposeUiTest {
        agent().use { agent ->
            pair(agent)
            clickInDeck("home-open")
            shows("chat-empty")
            onNodeWithTag("chat-empty").assertTextContains("Your assistant", substring = true)
            send(agent, "hello home")
            onNodeWithTag("chat-sessions").assertExists()
            onNodeWithTag("chat-more").assertDoesNotExist()
            onNodeWithTag("back").performClick()
            clickInDeck("home-open")
            shows("msg-claude")
            assertEquals(1, agent.chat.ids().size)
        }
    }

    @Test
    fun `a quick question is a new chat each time, without a sessions list`() = runComposeUiTest {
        agent().use { agent ->
            pair(agent)
            clickInDeck("home-quick")
            send(agent, "feet in a mile")
            onNodeWithTag("chat-sessions").assertDoesNotExist()
            onNodeWithTag("chat-new").performClick()
            pollUntil("a second chat") { agent.chat.ids().size == 2 }
            onNodeWithTag("new-confirm").assertDoesNotExist()
        }
    }

    @Test
    fun `the connections view lists states and errors`() = runComposeUiTest {
        agent().use { agent ->
            agent.assistant.connections += Triple("calendar", "started", null)
            agent.assistant.connections += Triple("notes", "failed", "Its command wasn't found on this PC.")
            agent.assistant.connectionsError = "connections.json is missing, so no connections are loaded."
            pair(agent)
            clickInDeck("home-connections")
            shows("connection-state-notes")
            onNodeWithTag("connection-state-calendar").assertTextEquals("Started")
            onNodeWithTag("connection-state-notes").assertTextEquals("Failed")
            onNodeWithTag("connection-error-notes").assertTextEquals("Its command wasn't found on this PC.")
            onNodeWithTag("connections-error").assertTextContains("missing", substring = true)
            onNodeWithTag("connections-close").performClick()
            pollUntil("the view to close") { onAllNodes(hasTestTag("connections")).fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun `an older agent has no Home`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            pair(agent)
            shows("host-health")
            onNodeWithTag("home-card").assertDoesNotExist()
        }
    }
}
