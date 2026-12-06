package com.lilayam.dellservertools.e2e

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The "Needs you" panel when `sessions/state` fails: unknown, never "nobody waits" (which would also count as seen).
 * Its own class (own JVM): a third pairing test in ClaudeAlertsE2ETest lets an earlier test's PC show up in the next.
 */
@RunWith(AndroidJUnit4::class)
class ClaudeAlertsCheckFailsE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost

    @Before
    fun startAgent() {
        agent = FakeClaudeHost()
    }

    @After
    fun stopAgent() = agent.close()

    private fun waitForTag(tag: String) = waitUntil { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    private fun absent(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty()

    @Test
    fun aFailingCheckShowsUnknownNotNobodyWaiting() {
        agent.hasSessionState = true
        agent.liveStateAnswer = 500 to """{"error": "internal", "code": "internal"}"""
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1.0)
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

        waitForTag("needs-you-unknown")
        assertTrue(absent("needs-you-none"))

        // The check works again: the deck's next refresh shows the wait.
        agent.liveStateAnswer = null
        compose.onNodeWithTag("claude-refresh").performClick()
        waitForTag("needs-you-s1")

        // A warning that arrives above the panel shows without scrolling: the deck, at its top, stays there.
        agent.apiKeyPresent = true
        compose.onNodeWithTag("claude-refresh").performClick()
        waitForTag("claude-api-key-warning")
        compose.onNodeWithTag("claude-api-key-warning").assertIsDisplayed()
    }
}
