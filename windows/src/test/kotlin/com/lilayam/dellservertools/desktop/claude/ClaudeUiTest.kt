package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.desktop.storage.SecretKind
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Pairing, the Control Deck and chat, driven through test tags against FakeClaudeHost. */
@OptIn(ExperimentalTestApi::class)
class ClaudeUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag to show") { onNodeWithTag(tag).assertIsDisplayed(); true }

    /** Scrolls the folder list to [tag] once the agent's folders have arrived. */
    private fun ComposeUiTest.scrollTo(tag: String) = pollUntil("folder list item $tag") {
        onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag))
        true
    }

    private fun ComposeUiTest.pairThroughUi(s: Services, agent: FakeClaudeHost) {
        setContent { App(s) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        shows("claude-folders")
    }

    @Test
    fun `pair a Linux PC, then start a folder and read host health and worktrees`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            val p = s.profiles.value.single()
            assertEquals(ServerType.LINUX_CLAUDE, p.type)
            assertNotNull(s.secrets.load(p.id, SecretKind.CLAUDE_DEVICE))
            assertEquals(1, agent.devices.size)

            shows("host-health")
            // The Home and Builds cards sit above the header now, so it may be scrolled out; the defaults also come later.
            scrollTo("claude-defaults")
            shows("claude-defaults")
            scrollTo("start-myproject")
            onNodeWithTag("start-myproject").performClick()
            pollUntil("the start") { agent.actions.contains("myproject start") }
            scrollTo("disk-myproject")
            onNodeWithTag("disk-myproject").performClick()
            shows("worktrees-myproject")
        }
    }

    @Test
    fun `a revoked computer is offered pairing again`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            agent.devices.clear()
            onNodeWithTag("claude-refresh").performClick()
            shows("claude-repair")
            onNodeWithTag("claude-repair").performClick()
            shows("field:pairCode")
        }
    }

    @Test
    fun `chat with Claude in a folder and answer its permission question, with no mode picker`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasChat = true
            agent.hasSessions = true
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            scrollTo("chat-myproject")
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")  // no session yet and Remote Control off: it asks
            onNodeWithTag("start-new").performClick()
            shows("chat-input")
            onNodeWithTag("chat-mode").assertDoesNotExist()
            onNodeWithTag("chat-input").performTextInput("hello from windows")
            onNodeWithTag("chat-send").performClick()
            pollUntil("the message") { agent.chat.sent.any { it.text == "hello from windows" } }
            shows("msg-claude")

            onNodeWithTag("chat-input").performTextInput("ask permission")
            onNodeWithTag("chat-send").performClick()
            shows("permission-allow")
            onNodeWithTag("permission-allow").performClick()
            pollUntil("the answer") { agent.chat.answers.isNotEmpty() }
            assertTrue(agent.chat.modes.isEmpty())

            onNodeWithTag("chat-sessions").performClick()
            shows("sessions-sheet")
            onNodeWithTag("sessions-close").performClick()
            onNodeWithTag("back").performClick()
            shows("claude-folders")
        }
    }

    /** The "Summarized to stay fast" line when the PC compacted a long chat (Android's chat-compacted), with its token counts. */
    @Test
    fun `a chat the PC summarized shows the Summarized to stay fast line`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasChat = true
            agent.hasSessions = true
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            scrollTo("chat-myproject")
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")  // no session yet and Remote Control off: it asks
            onNodeWithTag("start-new").performClick()
            shows("chat-input")
            onNodeWithTag("chat-input").performTextInput("compact now")
            onNodeWithTag("chat-send").performClick()
            shows("chat-compacted")
            onNodeWithTag("chat-compacted").assertTextContains("Summarized to stay fast (182k \u2192 22k)")
        }
    }

    /** Starts a chat through the agent and archives its conversation: the folder's only session is archived. */
    private fun archivedOnlySession(agent: FakeClaudeHost): String {
        agent.hasChat = true
        agent.hasSessions = true
        val id = agent.chat.start("myproject", true).getString("id")
        val old = agent.chat.sessionOf(id)
        agent.chat.archive("myproject", old, true)
        return old
    }

    @Test
    fun `chat asks when every session is archived, and New session leaves them archived`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            val old = archivedOnlySession(agent)
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            scrollTo("chat-myproject")
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithTag("start-take-over").assertDoesNotExist()
            onNodeWithTag("start-new").performClick()
            shows("chat-input")
            assertEquals(2, agent.chat.ids().size)
            assertEquals(setOf(old), agent.chat.archivedIds())
        }
    }

    @Test
    fun `Choose from Sessions opens the list and Cancel opens nothing`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            archivedOnlySession(agent)
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            val starts = agent.starts.size
            scrollTo("chat-myproject")
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithTag("start-sessions").performClick()
            shows("sessions-sheet")
            onNodeWithTag("sessions-close").performClick()
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithText("Cancel").performClick()
            pollUntil("the dialog closing") { onAllNodesWithTag("start-chat-dialog").fetchSemanticsNodes().isEmpty() }
            assertEquals(starts, agent.starts.size)
        }
    }
}
