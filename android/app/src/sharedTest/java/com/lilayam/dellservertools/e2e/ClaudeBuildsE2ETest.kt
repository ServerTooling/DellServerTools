package com.lilayam.dellservertools.e2e

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeAgentBuilds
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The Builds screen: reading and approving a spec, starting a build, and what a build asks and reports. */
@RunWith(AndroidJUnit4::class)
class ClaudeBuildsE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost

    @Before
    fun startAgent() {
        agent = FakeClaudeHost()
    }

    @After
    fun stopAgent() = agent.close()

    private fun shown(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun scrollTo(list: String, tag: String) = waitUntil {
        try {
            compose.onNodeWithTag(list).performScrollToNode(hasTestTag(tag))
            true
        } catch (_: AssertionError) {
            false // not there yet
        }
    }

    /** Through the click action: Robolectric's small screen can put a button below the window. */
    private fun press(tag: String) {
        // Enabled: buttons are off while an earlier tap is still on its way to the PC.
        waitUntil { compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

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
        waitForDeck()
    }

    @Test
    fun aSpecIsReadApprovedAndBuilt() {
        agent.builds.enabled = true
        agent.builds.specs += FakeAgentBuilds.Spec("myproject", "2026-01-31-dark-mode-design.md", "Dark mode",
            "# Dark mode\n<!-- a comment -->\n## Goal\nA dark look.\n")
        pairAndOpen()
        deckGo("open-builds")
        press("open-builds")
        scrollTo("builds-list", "spec-2026-01-31-dark-mode-design.md")
        press("spec-2026-01-31-dark-mode-design.md")
        waitUntil { shown("spec-text") }
        compose.onNodeWithTag("spec-text").assertTextContains("<!-- a comment -->", substring = true)
        assertTrue(!shown("spec-approve") && !shown("spec-build"))
        press("spec-next")
        press("spec-approve")
        press("spec-build")
        waitUntil { shown("run-status") }

        val run = agent.builds.runs.single()
        run.done = 1
        run.ask = "npm test"
        scrollTo("run-detail", "permission-allow")
        compose.onNodeWithTag("permission-detail").assertTextContains("npm test", substring = true)
        press("permission-allow")
        waitUntil { run.ask == null }
        scrollTo("run-detail", "run-mode-auto")
        press("run-mode-auto")
        waitUntil { run.mode == "auto" }
        scrollTo("run-detail", "run-stop")
        press("run-stop")
        press("run-stop-confirm")
        waitUntil { run.status == "stopped" }
        compose.onNodeWithContentDescription("Back").performClick()
        scrollTo("builds-list", "runs-history")
        scrollTo("builds-list", "run-${run.id}")
    }

    @Test
    fun aFailedBuildNeedsYouOnTheDeckUntilDismissed() {
        agent.builds.enabled = true
        agent.hasSessionState = true
        val run = FakeAgentBuilds.Run("00000000000000ff", "myproject", "Dark mode").apply { done = 2; end("timed_out", "It took too long.") }
        agent.builds.runs += run
        agent.liveSessions += FakeClaudeHost.Live("s1", null, "Build: Dark mode", "needs_you", "input", "It took too long.", 1.5, run = run.id)
        pairAndOpen()
        deckGo("needs-you-run-${run.id}")
        press("needs-you-run-${run.id}")
        waitUntil { shown("run-error") }
        compose.onNodeWithTag("run-status").assertTextContains("Timed out · 2 of 3 steps", substring = true)
        scrollTo("run-detail", "run-dismiss")
        press("run-dismiss")
        waitUntil { run.group == "history" }
        assertEquals("runs/${run.id}/dismiss", agent.builds.posts.single().first)
    }

    @Test
    fun anOlderAgentHasNoBuilds() {
        pairAndOpen()
        deckGo("claude-agent-version")  // System: the PC answered, and has no Builds row
        assertTrue(!shown("open-builds"))
    }
}
