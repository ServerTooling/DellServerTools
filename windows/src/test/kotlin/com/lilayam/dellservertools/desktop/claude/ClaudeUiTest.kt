package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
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
    private fun ComposeUiTest.shows(tag: String) =
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag(tag).assertIsDisplayed() }.isSuccess }

    /** Scrolls the folder list to [tag] once the agent's folders have arrived. */
    private fun ComposeUiTest.scrollTo(tag: String) = waitUntil(timeoutMillis = 10_000) {
        runCatching { onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag)) }.isSuccess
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
            onNodeWithTag("claude-defaults").assertIsDisplayed()
            scrollTo("start-myproject")
            onNodeWithTag("start-myproject").performClick()
            waitUntil(timeoutMillis = 10_000) { agent.actions.contains("myproject start") }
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
            shows("chat-input")
            onNodeWithTag("chat-mode").assertDoesNotExist()
            onNodeWithTag("chat-input").performTextInput("hello from windows")
            onNodeWithTag("chat-send").performClick()
            waitUntil(timeoutMillis = 10_000) { agent.chat.sent.any { it.text == "hello from windows" } }
            shows("msg-claude")

            onNodeWithTag("chat-input").performTextInput("ask permission")
            onNodeWithTag("chat-send").performClick()
            shows("permission-allow")
            onNodeWithTag("permission-allow").performClick()
            waitUntil(timeoutMillis = 10_000) { agent.chat.answers.isNotEmpty() }
            assertTrue(agent.chat.modes.isEmpty())

            onNodeWithTag("chat-sessions").performClick()
            shows("sessions-sheet")
            onNodeWithTag("sessions-close").performClick()
            onNodeWithTag("back").performClick()
            shows("claude-folders")
        }
    }
}
