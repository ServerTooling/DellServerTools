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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Control Deck's usage gauges and memory shortcuts, and the Memory screen, through test tags. */
@OptIn(ExperimentalTestApi::class)
class MemoryUiTest {
    private fun ComposeUiTest.shows(tag: String) =
        pollUntil { onNodeWithTag(tag).assertIsDisplayed(); true }

    private fun ComposeUiTest.has(tag: String) = onAllNodesWithTagCount(tag) > 0

    private fun ComposeUiTest.onAllNodesWithTagCount(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size

    private fun ComposeUiTest.scrollDeckTo(tag: String) = pollUntil {
        onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag)); true
    }

    private fun ComposeUiTest.scrollListTo(tag: String) = pollUntil {
        onNodeWithTag("memory-list").performScrollToNode(hasTestTag(tag)); true
    }

    private fun ComposeUiTest.pair(agent: FakeClaudeHost) {
        val s = Services.open(Files.createTempDirectory("dst-mem").toFile())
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
    fun `the usage card keeps its Sessions toggle when a banner appears above it`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasUsage = true
            pair(agent)
            // Scroll and check in one poll: deck items that load meanwhile can move the card after a lone scroll.
            pollUntil {
                onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("usage-by-session"))
                onNodeWithTag("usage-by-session").assertIsDisplayed()
                true
            }
            onNodeWithTag("usage-by-session").performClick()
            onNodeWithTag("usage-who-1").assertTextContains("fedc9876", substring = true)

            // The API-key warning is inserted above the card on refresh, shifting its position in the list.
            agent.apiKeyPresent = true
            onNodeWithTag("claude-refresh").performClick()
            scrollDeckTo("claude-api-key-warning")
            scrollDeckTo("usage-card")
            onNodeWithTag("usage-who-1").assertTextContains("fedc9876", substring = true)
        }
    }

    @Test
    fun `usage gauges show on the deck, marked as an estimate, with who spent it`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasUsage = true
            agent.hasMemory = true
            pair(agent)
            scrollDeckTo("usage-card")
            shows("usage-estimate")
            onNodeWithTag("usage-5-hour-total").assertTextEquals("934K tokens")
            onNodeWithTag("usage-5-hour-parts").assertTextEquals("in 120 · out 4K · cache read 900K · cache write 30K")
            onNodeWithTag("usage-5-hour-reset").assertTextContains("Resets in 3h 20m", substring = true)
            onNodeWithTag("usage-7-day-total").assertTextEquals("3.2M tokens")
            onNodeWithTag("usage-caveat").assertTextContains("Estimate from this PC's transcripts", substring = true)
            onNodeWithTag("usage-who-0").assertTextContains("myproject", substring = true)
            onNodeWithTag("usage-who-0").assertTextContains("7d 2.5M · 5h 934K", substring = true)
            onNodeWithTag("usage-by-session").performClick()
            onNodeWithTag("usage-who-1").assertTextContains("waiting-one · fedc9876", substring = true)
        }
    }

    @Test
    fun `an older agent shows no gauges and no memory`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            pair(agent)
            shows("host-health")
            assertFalse(has("usage-card"))
            assertFalse(has("memory-card"))
        }
    }

    @Test
    fun `browse, search, view, edit, add and delete memories`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasMemory = true
            agent.memory.seed("tea-preference", "Prefers green tea", "user", "Likes it without sugar.")
            agent.memory.seed("deploy-notes", "Runs on the NAS", "project", "Deploys at night.")
            pair(agent)
            scrollDeckTo("open-memory")
            onNodeWithTag("open-memory").performClick()
            shows("memory-row-tea-preference")
            shows("memory-row-deploy-notes")

            onNodeWithTag("memory-search").performTextInput("green")
            pollUntil { !has("memory-row-deploy-notes") }
            onNodeWithTag("memory-search").performTextReplacement("zzz")
            shows("memory-no-match")
            onNodeWithTag("memory-search").performTextReplacement("")
            shows("memory-row-deploy-notes")

            onNodeWithTag("memory-row-tea-preference").performClick()
            shows("memory-detail-body")
            onNodeWithTag("memory-detail-body").assertTextEquals("Likes it without sugar.")
            onNodeWithTag("memory-edit").performClick()
            onNodeWithTag("memory-field-description").performTextReplacement("Prefers green tea and oolong")
            onNodeWithTag("memory-field-body").performTextReplacement("Hot.")
            onNodeWithTag("memory-save").performClick()
            pollUntil { agent.memory.entries.getValue("tea-preference").body == "Hot." }
            shows("memory-detail-description")
            onNodeWithTag("memory-detail-description").assertTextEquals("Prefers green tea and oolong")

            onNodeWithTag("back").performClick()
            shows("memory-add")
            onNodeWithTag("memory-add").performClick()
            onNodeWithTag("memory-field-name").performTextInput("Bad Name")
            shows("memory-field-name")
            onNodeWithTag("memory-save").performClick()
            shows("memory-error")
            assertFalse(agent.memory.entries.containsKey("Bad Name"))
            onNodeWithTag("memory-field-name").performTextReplacement("coffee")
            onNodeWithTag("memory-field-description").performTextInput("Dislikes coffee")
            onNodeWithTag("memory-type-feedback").performClick()
            onNodeWithTag("memory-save").performClick()
            pollUntil { agent.memory.entries.containsKey("coffee") }
            assertEquals("feedback", agent.memory.entries.getValue("coffee").type)

            // A name that is taken: 409, and the form stays.
            onNodeWithTag("back").performClick()
            onNodeWithTag("memory-add").performClick()
            onNodeWithTag("memory-field-name").performTextInput("coffee")
            onNodeWithTag("memory-field-description").performTextInput("Again")
            onNodeWithTag("memory-save").performClick()
            pollUntil {
                onNodeWithTag("memory-error").assertTextContains("already exists", substring = true); true
            }
            onNodeWithTag("memory-cancel").performClick()

            scrollListTo("memory-row-coffee")
            onNodeWithTag("memory-row-coffee").performClick()
            shows("memory-delete")
            onNodeWithTag("memory-delete").performClick()
            onNodeWithTag("memory-delete-cancel").performClick()
            assertTrue(agent.memory.entries.containsKey("coffee"))
            onNodeWithTag("memory-delete").performClick()
            onNodeWithTag("memory-delete-confirm").performClick()
            pollUntil { !agent.memory.entries.containsKey("coffee") }
            shows("memory-row-tea-preference")
        }
    }

    @Test
    fun `remember this on the deck saves a memory`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasMemory = true
            pair(agent)
            scrollDeckTo("remember-this")
            onNodeWithTag("remember-this").performClick()
            shows("memory-capture-text")
            onNodeWithTag("memory-capture-text").performTextInput("Buy oat milk")
            onNodeWithTag("memory-capture-save").performClick()
            pollUntil { agent.memory.entries.containsKey("buy-oat-milk") }
            assertEquals("Buy oat milk", agent.memory.entries.getValue("buy-oat-milk").body)
            scrollDeckTo("memory-saved-note")
            onNodeWithTag("memory-saved-note").assertTextEquals("Saved as buy-oat-milk.")
        }
    }
}
