package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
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
import com.lilayam.dellservertools.testing.FakeAgentBuilds
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Builds screen: reading and approving a spec, starting a build, and what a build asks and reports. */
@OptIn(ExperimentalTestApi::class)
class BuildsUiTest {
    private fun ComposeUiTest.click(tag: String, list: String? = null) {
        pollUntil("$tag to show") {
            if (list != null) onNodeWithTag(list).performScrollToNode(hasTestTag(tag))
            onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled() // off while an earlier click is on its way
            true
        }
        onNodeWithTag(tag).performClick()
    }

    private fun ComposeUiTest.says(tag: String, text: String) =
        pollUntil("$tag to say $text") { onNodeWithTag(tag).assertTextContains(text, substring = true); true }

    private fun ComposeUiTest.pair(agent: FakeClaudeHost) {
        val s = Services.open(Files.createTempDirectory("dst-builds").toFile())
        setContent { App(s) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        pollUntil("the deck") { onNodeWithTag("claude-folders").assertIsDisplayed(); true }
    }

    @Test
    fun `a spec is read, approved and built`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            agent.builds.specs += FakeAgentBuilds.Spec("myproject", "2026-01-31-dark-mode-design.md", "Dark mode",
                "# Dark mode\n<!-- a comment -->\n## Goal\nA dark look.\n")
            pair(agent)
            click("open-builds", "claude-folders")
            click("spec-2026-01-31-dark-mode-design.md", "builds-list")
            says("spec-text", "<!-- a comment -->")
            onNodeWithTag("spec-approve").assertDoesNotExist()
            onNodeWithTag("spec-build").assertDoesNotExist()
            click("spec-next")
            click("spec-approve")
            click("spec-build")
            pollUntil("the build") { agent.builds.runs.size == 1 }
            val run = agent.builds.runs.single()
            run.done = 1
            run.ask = "npm test"
            says("run-status", "Needs permission · 1 of 3 steps")
            says("permission-detail", "npm test")
            click("permission-deny", "run-detail")
            pollUntil("the answer") { run.ask == null }
            assertEquals(false, agent.builds.posts.last().second.getBoolean("allow"))
            says("run-status", "Running")
            click("run-mode-auto", "run-detail")
            pollUntil("the mode") { run.mode == "auto" }
            click("run-stop", "run-detail")
            click("run-stop-confirm")
            pollUntil("the stop") { run.status == "stopped" }
            says("run-status", "Stopped")
            click("back")
            pollUntil("the history") { onNodeWithTag("builds-list").performScrollToNode(hasTestTag("runs-history")); true }
        }
    }

    @Test
    fun `a failed build needs you on the deck until dismissed`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            agent.hasSessionState = true
            val run = FakeAgentBuilds.Run("00000000000000ff", "myproject", "Dark mode").apply { done = 2; end("timed_out", "It took too long.") }
            agent.builds.runs += run
            agent.liveSessions += FakeClaudeHost.Live("s1", null, "Build: Dark mode", "needs_you", "input", "It took too long.", 1.5, run = run.id)
            pair(agent)
            click("needs-you-run-${run.id}", "claude-folders")
            says("run-error", "It took too long.")
            says("run-status", "Timed out · 2 of 3 steps")
            click("run-dismiss", "run-detail")
            pollUntil("the dismissal") { run.group == "history" }
        }
    }

    @Test
    fun `an older agent has no builds`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            pair(agent)
            pollUntil("the PC's health") { onNodeWithTag("host-health").assertIsDisplayed(); true }
            onNodeWithTag("builds-card").assertDoesNotExist()
        }
    }
}
