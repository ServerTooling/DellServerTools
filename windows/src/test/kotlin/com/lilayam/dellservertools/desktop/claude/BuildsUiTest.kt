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
        if (list == "deck") with(DeckTest) { go(tag) }
        pollUntil("$tag to show") {
            if (list != null && list != "deck") onNodeWithTag(list).performScrollToNode(hasTestTag(tag))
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
        pollUntil("the deck") { onNodeWithTag("deck-menu").assertIsDisplayed(); true }
    }

    @Test
    fun `a spec is read, approved and built`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            agent.builds.specs += FakeAgentBuilds.Spec("myproject", "2026-01-31-dark-mode-design.md", "Dark mode",
                "# Dark mode\n<!-- a comment -->\n## Goal\nA dark look.\n")
            pair(agent)
            click("open-builds", "deck")
            click("spec-2026-01-31-dark-mode-design.md", "builds-list")
            says("spec-text", "<!-- a comment -->")
            onNodeWithTag("spec-approve").assertDoesNotExist()
            onNodeWithTag("spec-build").assertDoesNotExist()
            click("spec-next")
            click("spec-approve")
            says("spec-build-note", "pushed to GitHub")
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
    fun `a design being built shows its build, and a built one moves to built`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            val spec = FakeAgentBuilds.Spec("myproject", "2026-01-31-dark-mode-design.md", "Dark mode", "# Dark mode\nA dark look.\n")
                .apply { approvedHash = hash }
            agent.builds.specs += spec
            val run = FakeAgentBuilds.Run("00000000000000ff", "myproject", "Dark mode", spec.name, spec.hash)
            agent.builds.runs += run
            pair(agent)
            click("open-builds", "deck")
            click("spec-${spec.name}", "builds-list")
            says("spec-building", "being built now")
            onNodeWithTag("spec-build").assertDoesNotExist()
            click("spec-open-build")
            says("run-status", "Running")
            run.end("done")
            click("back")
            pollUntil("the built group") { onNodeWithTag("builds-list").performScrollToNode(hasTestTag("specs-built")); true }
            pollUntil("the design to say Built") {
                onNodeWithTag("spec-state-${spec.name}", useUnmergedTree = true).assertTextContains("Built", substring = true); true
            }
            click("spec-${spec.name}", "builds-list")
            says("spec-built", "Built already")
            onNodeWithTag("spec-build").assertDoesNotExist()
            click("spec-build-again")
            click("spec-build-again-confirm")
            pollUntil("the second build") { agent.builds.runs.size == 2 }
            assertEquals(true, agent.builds.posts.last().second.getBoolean("again"))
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
            click("needs-you-run-${run.id}", "deck")
            says("run-error", "It took too long.")
            says("run-status", "Timed out · 2 of 3 steps")
            click("run-dismiss", "run-detail")
            pollUntil("the dismissal") { run.group == "history" }
        }
    }

    private fun finished(agent: FakeClaudeHost, push: org.json.JSONObject) =
        FakeAgentBuilds.Run("00000000000000ee", "myproject", "Dark mode").apply {
            done = 3
            end("done")
            this.push = push
        }.also { agent.builds.runs += it }

    private fun ComposeUiTest.openRun(agent: FakeClaudeHost, run: FakeAgentBuilds.Run) {
        pair(agent)
        click("open-builds", "deck")
        click("run-${run.id}", "builds-list")
        pollUntil("the build") { onNodeWithTag("run-status").assertIsDisplayed(); true }
        onNodeWithTag("run-detail").performScrollToNode(hasTestTag("run-push"))
    }

    @Test
    fun `a pushed build offers to open the pull request page`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            openRun(agent, finished(agent, FakeAgentBuilds.pushed(FakeAgentBuilds.PR_URL)))
            says("run-push", "Pushed")
            onNodeWithTag("run-detail").performScrollToNode(hasTestTag("run-open-pr"))
            onNodeWithTag("run-open-pr").assertIsDisplayed()
            onNodeWithTag("run-push-action").assertDoesNotExist()
            assertEquals(emptyList<Any>(), agent.builds.posts.toList())
        }
    }

    @Test
    fun `a build that was not pushed says why`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            openRun(agent, finished(agent, FakeAgentBuilds.notPushed("uncommitted", "Not pushed: the worktree has uncommitted changes")))
            says("run-push", "Not pushed: the worktree has uncommitted changes")
            onNodeWithTag("run-push-action").assertDoesNotExist()
            onNodeWithTag("run-open-pr").assertDoesNotExist()
        }
    }

    @Test
    fun `a failed push is tried again`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            val run = finished(agent, FakeAgentBuilds.pushFailed("! [remote rejected]"))
            openRun(agent, run)
            says("run-push-detail", "remote rejected")
            says("run-push-action", "Push again")
            click("run-push-action", "run-detail")
            pollUntil("the push") { onNodeWithTag("run-detail").performScrollToNode(hasTestTag("run-open-pr")); true }
            assertEquals("runs/${run.id}/push", agent.builds.posts.single().first)
        }
    }

    @Test
    fun `a switched off build is pushed on a click, and the switch is set`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.builds.enabled = true
            val spec = FakeAgentBuilds.Spec("myproject", "2026-01-31-dark-mode-design.md", "Dark mode", "# Dark mode\n")
            agent.builds.specs += spec
            val run = finished(agent, FakeAgentBuilds.notPushed("switched_off", "Not pushed: switched off"))
            openRun(agent, run)
            says("run-push", "Not pushed: switched off")
            says("run-push-action", "Push")
            click("run-push-action", "run-detail")
            pollUntil("the push") { onNodeWithTag("run-detail").performScrollToNode(hasTestTag("run-open-pr")); true }
            assertEquals("runs/${run.id}/push", agent.builds.posts.single().first)
            click("back")
            click("spec-${spec.name}", "builds-list")
            click("spec-push-switch")
            pollUntil("the switch") { !spec.push }
            assertEquals("specs/settings" to false, agent.builds.posts.last().let { it.first to it.second.getBoolean("push") })
        }
    }

    @Test
    fun `an older agent has no builds`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            pair(agent)
            with(DeckTest) { go("host-health") }
            onNodeWithTag("open-builds").assertDoesNotExist()
        }
    }
}
