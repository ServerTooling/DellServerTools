package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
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

    /** Goes to the deck page [tag] lives on (opening its folder or menu) and scrolls to it. */
    private fun ComposeUiTest.scrollTo(tag: String) = with(DeckTest) { go(tag) }

    private fun ComposeUiTest.pairThroughUi(s: Services, agent: FakeClaudeHost) {
        setContent { App(s) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        shows("deck-menu")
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

            // Now opens first; host health and the defaults are on System, the folder's actions in the folder.
            shows("claude-now")
            scrollTo("host-health")
            shows("host-health")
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
    fun `chat with Claude in a folder, answer its permission question and switch the permission mode`() = runComposeUiTest {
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
            onNodeWithTag("chat-mode").assertTextContains("Manual", substring = true)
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

            // The four modes of the Claude app's mode sheet, and nothing that skips permission checks.
            onNodeWithTag("chat-mode").performClick()
            shows("mode-sheet")
            listOf("default", "acceptEdits", "plan", "auto").forEach { shows("mode-option-$it") }
            onNodeWithTag("mode-option-bypassPermissions").assertDoesNotExist()
            onNodeWithTag("mode-option-plan").performClick()
            pollUntil("the mode") { agent.chat.modes == listOf("plan") }
            shows("chat-mode-change")
            pollUntil("the picker confirms") { onNodeWithTag("chat-mode").assertTextContains("Plan", substring = true); true }

            onNodeWithTag("chat-sessions").performClick()
            shows("sessions-sheet")
            onNodeWithTag("sessions-close").performClick()
            onNodeWithTag("back").performClick()
            shows("deck-menu")
        }
    }

    /** Helpers Claude starts show in a rail beside the chat, each opening its own log, followed while it runs. */
    @Test
    fun `helpers show in a rail beside the chat and open their logs`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasChat = true
            agent.hasSessions = true
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            scrollTo("chat-myproject")
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithTag("start-new").performClick()
            shows("chat-input")
            agent.chat.eventTime = System.currentTimeMillis() / 1000.0 - 250
            onNodeWithTag("chat-input").performTextInput("start helpers for the tests and the CI logs")
            onNodeWithTag("chat-send").performClick()
            shows("helpers-rail")
            val chat = agent.chat.ids().single()
            pollUntil("the summary") { onNodeWithTag("helpers-summary").assertTextContains("2 helpers · Run the tests", substring = true); true }

            agent.chat.helperStep(chat, "htests", "Bash: go test ./...")
            agent.chat.helperSaid(chat, "htests", "42 of 42 tests pass so far.")
            pollUntil("the step") { onNodeWithText("Bash: go test ./...", substring = true).assertExists(); true }
            onNodeWithTag("helper-htests").performClick()
            shows("helper-log")
            pollUntil("the log lines") { onNodeWithText("42 of 42 tests pass so far.").assertExists(); true }
            onNodeWithText("› Bash: go test ./...").assertExists()
            onNodeWithTag("helper-log-facts").assertTextContains("following live", substring = true)
            agent.chat.helperEnd(chat, "htests", "completed", "All 42 tests pass.")
            shows("helper-log-summary")
            val reads = agent.chat.helperReads
            Thread.sleep(4000)
            assertEquals(reads, agent.chat.helperReads, "an ended helper's log is read no more")
            onNodeWithTag("helper-log-close").performClick()
            pollUntil("the log to close") { onNodeWithTag("helper-log").assertDoesNotExist(); true }

            // The chat's agent line opens the same log.
            pollUntil("the summary") { onNodeWithTag("helpers-summary").assertTextContains("1 helper · Read the CI logs", substring = true); true }
            onNodeWithText("▸ Ran 2 agents").performClick()
            pollUntil("the log links") { onAllNodesWithTag("tool-open-log").fetchSemanticsNodes().size == 2 }
            onAllNodesWithTag("tool-open-log")[0].performClick()
            shows("helper-log-summary")
            onNodeWithTag("helper-log-close").performClick()
            assertTrue(onAllNodesWithText("42 of 42 tests pass so far.").fetchSemanticsNodes().isEmpty())
        }
    }

    /** A message the agent refuses as too long says why next to "Not sent", keeps its text, and offers no Retry. */
    @Test
    fun `a message too long for the agent says why and keeps its text`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasChat = true
            agent.hasSessions = true
            agent.chatSendMaxBody = 4096  // an older agent
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pairThroughUi(s, agent)
            scrollTo("chat-myproject")
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithTag("start-new").performClick()
            shows("chat-input")
            onNodeWithTag("chat-input").performTextInput("error: line ".repeat(400))
            onNodeWithTag("chat-send").performClick()
            // The long bubble can push its footer off screen: it exists, which is what the user can scroll to.
            pollUntil("the reason") { onNodeWithTag("msg-fail-reason").assertExists(); true }
            onNodeWithTag("msg-fail-reason").assertTextContains("Too long for this PC's agent. Attach it as a file instead.")
            onNodeWithText("Not sent").assertExists()
            onNodeWithTag("msg-retry").assertDoesNotExist()
            onNodeWithText("error: line", substring = true).assertExists()
            assertTrue(agent.chat.sent.isEmpty())
            // The long reason wraps beside Discard instead of squeezing it to one letter per line.
            val discard = onNodeWithTag("msg-discard").fetchSemanticsNode().boundsInRoot
            assertTrue(discard.width > discard.height, "Discard is squeezed: $discard")
            // Folded to its first characters; "Show all" unfolds it. The count is of the text as sent (trailing space trimmed).
            onNodeWithTag("msg-expand").assertTextContains("Show all (4,799 characters)")
            onNodeWithTag("msg-expand").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            onNodeWithText("error: line ".repeat(400).trimEnd(), substring = true).assertExists()
            onNodeWithTag("msg-expand").assertTextContains("Show less")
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
