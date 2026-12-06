package com.lilayam.dellservertools.e2e

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Memory and usage on a paired Linux PC: the deck's gauges and shortcuts, the Memory screen, capture and sharing. */
@RunWith(AndroidJUnit4::class)
class MemoryE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost

    @Before
    fun startAgent() {
        agent = FakeClaudeHost().apply { hasMemory = true; hasUsage = true }
    }

    @After
    fun stopAgent() = agent.close()

    private fun has(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    /** Waits until [tag] is no longer on screen; on a timeout the failure shows what is. */
    private fun waitForGone(tag: String) {
        try {
            waitUntil { !has(tag) }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val screen = compose.onAllNodes(androidx.compose.ui.test.isRoot()).printToString(maxDepth = Int.MAX_VALUE)
            throw AssertionError("\"$tag\" never went away. Screen:\n$screen", e)
        }
    }

    private fun waitForTag(tag: String) = waitUntil { has(tag) }

    private fun pair() {
        launch()
        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "Workstation")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
        // The card checks that the agent's port answers; let that finish before the test moves on.
        waitForText("Online")
    }

    private fun openDeck() {
        compose.onNodeWithText("Workstation").performClick()
        waitForText("Agent 1.0.0 · API v1")
    }

    /** Scrolls the deck to [tag] and clicks it through its action (a snackbar may cover the list's bottom). */
    private fun tapInDeck(tag: String) {
        waitForTag("claude-folders")
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun showInDeck(tag: String) {
        waitForTag("claude-folders")
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag))
    }

    /** Clicks through the action: a button at the very edge of the small test screen can miss a touch. */
    private fun press(tag: String) {
        waitForTag(tag)
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun tapInList(tag: String) {
        compose.onNodeWithTag("memory-list").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test
    fun usageGaugesShowOnTheDeckMarkedAsAnEstimate() {
        pair()
        openDeck()
        showInDeck("usage-card")
        waitForTag("usage-estimate")
        compose.onNodeWithTag("usage-5-hour-total").assertTextEquals("934K tokens")
        compose.onNodeWithTag("usage-5-hour-parts").assertTextEquals("in 120 · out 4K · cache read 900K · cache write 30K")
        compose.onNodeWithTag("usage-5-hour-reset").assertTextContains("Resets in 3h 20m", substring = true)
        compose.onNodeWithTag("usage-7-day-total").assertTextEquals("3.2M tokens")
        compose.onNodeWithTag("usage-7-day-reset").assertTextContains("Resets in 2d 0h", substring = true)
        compose.onNodeWithTag("usage-caveat").assertTextContains("Estimate from this PC's transcripts", substring = true)

        // Who spent it: folders first, then sessions.
        compose.onNodeWithTag("usage-who-0").assertTextContains("myproject", substring = true)
        compose.onNodeWithTag("usage-who-0").assertTextContains("7d 2.5M · 5h 934K", substring = true)
        compose.onNodeWithText("Sessions").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("usage-who-0").assertTextContains("myproject · 0123abcd", substring = true)
        compose.onNodeWithTag("usage-who-1").assertTextContains("waiting-one · fedc9876", substring = true)
    }

    @Test
    fun usageCardKeepsItsSessionsToggleWhenABannerAppearsAboveIt() {
        pair()
        openDeck()
        showInDeck("usage-card")
        compose.onNodeWithText("Sessions").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("usage-who-1").assertTextContains("fedc9876", substring = true)

        // The API-key warning is inserted above the card on refresh, shifting its position in the list.
        agent.apiKeyPresent = true
        press("claude-refresh")
        waitUntil {
            runCatching { compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("claude-api-key-warning")) }.isSuccess
        }
        showInDeck("usage-card")
        compose.onNodeWithTag("usage-who-1").assertTextContains("fedc9876", substring = true)
    }

    @Test
    fun anOlderAgentShowsNoGaugesAndNoMemory() {
        agent.hasUsage = false
        agent.hasMemory = false
        pair()
        openDeck()
        waitForTag("claude-folders")
        waitForText("Host health")
        assertFalse(has("usage-card"))
        assertFalse(has("memory-card"))
        assertFalse(has("remember-this"))
    }

    @Test
    fun browseSearchViewEditAddAndDeleteMemories() {
        agent.memory.seed("tea-preference", "Prefers green tea", "user", "Likes it without sugar.")
        agent.memory.seed("deploy-notes", "Runs on the NAS", "project", "Deploys at night.")
        pair()
        openDeck()
        tapInDeck("open-memory")
        waitForTag("memory-row-tea-preference")
        waitForTag("memory-row-deploy-notes")

        // Search narrows the list; a miss says so.
        type("memory-search", "green")
        waitUntil { !has("memory-row-deploy-notes") }
        assertTrue(has("memory-row-tea-preference"))
        type("memory-search", "zzz", replace = true)
        waitForTag("memory-no-match")
        type("memory-search", "", replace = true)
        waitForTag("memory-row-deploy-notes")

        // View.
        tapInList("memory-row-tea-preference")
        waitForText("Likes it without sugar.")
        compose.onNodeWithTag("memory-detail-description").assertTextEquals("Prefers green tea")

        // Edit: the name is fixed, the rest replaces the memory.
        press("memory-edit")
        type("memory-field-description", "Prefers green tea and oolong", replace = true)
        type("memory-field-body", "Likes it without sugar. Hot.", replace = true)
        press("memory-save")
        waitForGone("memory-save")
        compose.onNodeWithTag("memory-detail-description").assertTextEquals("Prefers green tea and oolong")
        assertEquals("Prefers green tea and oolong", agent.memory.entries.getValue("tea-preference").description)
        assertEquals("Likes it without sugar. Hot.", agent.memory.entries.getValue("tea-preference").body)

        // Back to the list, add a new one; a bad name is explained before anything is sent.
        press("memory-edit")
        press("memory-cancel")
        compose.onNodeWithContentDescription("Back").performClick()
        waitForTag("memory-add")
        press("memory-add")
        type("memory-field-name", "Bad Name")
        waitForText("Use lowercase letters and digits", substring = true)
        type("memory-field-name", "coffee", replace = true)
        type("memory-field-description", "Dislikes coffee")
        press("memory-type-feedback")
        type("memory-field-body", "Too bitter.")
        press("memory-save")
        waitUntil { !has("memory-save") }
        waitForText("Too bitter.")
        assertEquals("feedback", agent.memory.entries.getValue("coffee").type)

        // A name that is taken is refused by the agent (409) and the form stays.
        compose.onNodeWithContentDescription("Back").performClick()
        press("memory-add")
        type("memory-field-name", "coffee")
        type("memory-field-description", "Again")
        press("memory-save")
        waitForText("already exists", substring = true)
        press("memory-cancel")

        // Delete asks first.
        tapInList("memory-row-coffee")
        waitForText("Too bitter.")
        press("memory-delete")
        press("memory-delete-cancel")
        assertTrue(agent.memory.entries.containsKey("coffee"))
        press("memory-delete")
        press("memory-delete-confirm")
        waitUntil { !has("memory-row-coffee") && has("memory-row-tea-preference") }
        assertFalse(agent.memory.entries.containsKey("coffee"))
    }

    @Test
    fun aMemoryDeletedElsewhereIsReportedWhenOpened() {
        agent.memory.seed("tea", "d", body = "b")
        pair()
        openDeck()
        tapInDeck("open-memory")
        waitForTag("memory-row-tea")
        agent.memory.entries.remove("tea")
        tapInList("memory-row-tea")
        waitForText("That memory is gone", substring = true)
        // The list refreshes too.
        compose.onNodeWithContentDescription("Back").performClick()
        waitForTag("memory-empty")
    }

    @Test
    fun rememberThisFromTheDeckSavesAMemory() {
        pair()
        openDeck()
        tapInDeck("remember-this")
        waitForTag("memory-capture-text")
        type("memory-capture-text", "Buy oat milk")
        press("memory-capture-save")
        waitForText("Saved to memory as buy-oat-milk.")
        val m = agent.memory.entries.getValue("buy-oat-milk")
        assertEquals("Buy oat milk", m.body)
        assertEquals("reference", m.type)
    }

    @Test
    fun sharedTextIsSavedAsAMemory() {
        pair()
        launch(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "https://example.org/read-later")
            .putExtra(Intent.EXTRA_SUBJECT, "Read later"))
        // One paired PC: no choice to make.
        waitForTag("memory-capture-text")
        press("memory-capture-save")
        waitForText("Saved to memory as read-later.")
        val m = agent.memory.entries.getValue("read-later")
        assertEquals("https://example.org/read-later", m.body)
        assertEquals("Read later", m.description)
    }

    @Test
    fun sharingTextWithoutAPairedPcSaysSo() {
        launch(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "remember me"))
        waitForText("Pair a Linux PC first", substring = true)
        assertTrue(agent.memory.entries.isEmpty())
    }
}
