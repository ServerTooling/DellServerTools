package com.lilayam.dellservertools.e2e

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The Control Deck's top against the fake agent: the API-key warning and the "Needs you" panel. */
@RunWith(AndroidJUnit4::class)
class ClaudeAlertsE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost

    @Before
    fun startAgent() {
        agent = FakeClaudeHost()
    }

    @After
    fun stopAgent() = agent.close()

    private fun waitForTag(tag: String) = waitUntil { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun absent(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty()

    private fun pairAndOpen() {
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
        compose.onNodeWithText("Workstation").performClick()
        // The deck's header with the agent's version: the PC answered. The warning and the panel sit above it and can
        // push it below the fold of a small screen, where the lazy list doesn't compose it: scroll to it, then back up.
        waitForTag("claude-folders")
        val deck = compose.onNodeWithTag("claude-folders")
        waitUntil {
            try {
                deck.performScrollToNode(hasTestTag("claude-agent-version"))
                true
            } catch (_: AssertionError) {
                false // not there yet
            }
        }
        deck.performScrollToIndex(0)
    }

    @Test
    fun apiKeyWarningAndNeedsYouPanel() {
        agent.apiKeyPresent = true
        agent.hasSessionState = true
        agent.startRemoteControl("myproject")
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission",
            "Bash: npm test", System.currentTimeMillis() / 1000.0 - 300)
        agent.liveSessions += FakeClaudeHost.Live("t1", null, "scratch", "needs_you", "question", "Which branch?", null)
        agent.liveSessions += FakeClaudeHost.Live("w1", "waiting-one", "Busy one", "working")
        pairAndOpen()

        // The API key warning and the panel sit at the top of the deck.
        waitForTag("claude-api-key-warning")
        waitForTag("needs-you-s1")
        compose.onNodeWithText("NEEDS YOU [2]").assertExists()
        compose.onNodeWithText("PERMISSION · Bash: npm test").assertExists()
        compose.onNodeWithText("myproject · waiting 5m").assertExists()
        // On Remote Control: answered in the Claude app through the folder's link. Elsewhere: on the PC.
        compose.onNodeWithTag("needs-you-open-s1").assertTextEquals("ANSWER IN CLAUDE ↗")
        compose.onNodeWithText("QUESTION · Which branch?").assertExists()
        compose.onNodeWithText("Not on Remote Control: answer it on the PC.").assertExists()
        assertTrue(absent("needs-you-open-t1"))
        // Working sessions aren't listed.
        assertTrue(absent("needs-you-w1"))

        // Answered: the deck's next refresh empties the panel.
        agent.liveSessions.clear()
        compose.onNodeWithTag("claude-refresh").performClick()
        waitForTag("needs-you-none")
        compose.onNodeWithText("NEEDS YOU").assertExists()
    }

    @Test
    fun olderAgentShowsNoPanelAndNoWarning() {
        pairAndOpen()
        compose.waitForIdle()
        assertTrue(absent("needs-you"))
        assertTrue(absent("claude-api-key-warning"))
        assertEquals(0, agent.liveReads)
    }
}
