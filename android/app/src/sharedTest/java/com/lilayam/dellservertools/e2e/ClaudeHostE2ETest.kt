package com.lilayam.dellservertools.e2e

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A Linux PC (Claude): pairing from the form, then the Control Deck screen against the fake agent. */
@RunWith(AndroidJUnit4::class)
class ClaudeHostE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost

    @Before
    fun startAgent() {
        agent = FakeClaudeHost()
    }

    @After
    fun stopAgent() = agent.close()

    /**
     * Scrolls the deck's list to [tag] and clicks it. Through its click action rather than a touch at its position:
     * the "Paired with…" snackbar can still cover the bottom of the list.
     */
    private fun tapInDeck(tag: String) {
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun waitForTag(tag: String) = waitUntil { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    /** Waits until no card shows WORKING, i.e. every action's answer has been shown (buttons are enabled again). */
    private fun waitIdle() = waitUntil { compose.onAllNodes(androidx.compose.ui.test.hasText("WORKING")).fetchSemanticsNodes().isEmpty() }

    private fun showInDeck(tag: String) {
        waitUntil { compose.onAllNodes(hasTestTag("claude-folders")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag(tag))
    }

    private fun addAndPair() {
        launch()
        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "Workstation")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)

        // A wrong code is refused by the agent and nothing is saved.
        type("field-pair-code", "000000")
        tap("save")
        waitForText("Wrong or expired code", substring = true)
        assertTrue(agent.devices.isEmpty())

        type("field-pair-code", "123456", replace = true)
        tap("save")
        // The home screen's card (the form also shows "Workstation", in its name field).
        waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
        assertEquals(1, agent.devices.size)
        // The home card checks that the agent's port answers.
        waitForText("Online")
    }

    @Test
    fun pairThenManageFolders() {
        addAndPair()
        compose.onNodeWithText("Workstation").performClick()

        waitForText("Agent 1.0.0 · API v1")
        compose.onNodeWithText("New sessions: model Sonnet 5.5 · effort high").assertExists()

        // Host health: meters, uptime and headroom (waiting-one runs, at 2 GiB; 80 % of 24 GiB free fits 9 more).
        waitForTag("host-health")
        compose.onNodeWithTag("meter-cpu-detail").assertTextEquals("12% · 16 cores · load 0.52 0.40 0.31")
        compose.onNodeWithTag("meter-ram-detail").assertTextEquals("8.0 GB of 32 GB · 24 GB free")
        compose.onNodeWithTag("meter-disk-detail").assertTextEquals("256 GB of 1.0 TB · 768 GB free · ~/repos")
        compose.onNodeWithTag("host-uptime").assertTextContains("PC up 1d 1h", substring = true)
        compose.onNodeWithTag("host-headroom").assertTextEquals("1 running · room for ~9 more at 2.0 GB each (by RAM)")
        compose.onNodeWithTag("host-folders").assertTextEquals("Folders 10 GB · worktrees 7.5 GB in 6")

        // Folder disk use; tapping it lists the worktrees, biggest first, the stale one last.
        showInDeck("disk-myproject")
        compose.onNodeWithTag("disk-myproject").assertTextEquals("Disk 10 GB · 6 worktrees 7.5 GB · 1 prunable · clean up?  ▸")
        showInDeck("disk-waiting-one")
        compose.onNodeWithTag("disk-waiting-one").assertTextEquals("Disk 512 MB")
        tapInDeck("disk-myproject")
        waitForTag("worktrees-myproject")
        compose.onNodeWithText("fix-1 · 1.5 GB · .claude/worktrees/agent-1").assertExists()
        compose.onNodeWithText("fix-6 · gone · .claude/worktrees/agent-6").assertExists()
        showInDeck("folder-myproject")
        compose.onNodeWithTag("health-myproject").assertExists()
        waitForText("OFFLINE")

        // Start: the card turns Online and offers the session link.
        tapInDeck("start-myproject")
        waitUntil { "myproject start" in agent.actions }
        waitIdle()
        waitForTag("open-myproject")
        waitForText("ONLINE")
        compose.onNodeWithTag("open-myproject").assertTextEquals("OPEN SESSION ↗")

        // Its conversation archived: still Online, and the button says it starts a new conversation.
        agent.endSession("myproject")
        compose.onNodeWithTag("claude-refresh").performClick()
        waitForText("NEW SESSION +")
        compose.onNodeWithTag("open-myproject").assertTextEquals("NEW SESSION +")
        // The refresh also read what the now-running session uses, and its age.
        waitForTag("stats-myproject")
        compose.onNodeWithTag("stats-myproject").assertTextEquals("CPU 0.3% · RAM 2.0 GB · 42 procs · up 2h 5m")

        // Auto start on reboot.
        compose.onNodeWithTag("autostart-myproject").assertIsOff()
        tapInDeck("autostart-myproject")
        waitUntil { "myproject autostart true" in agent.actions }
        waitIdle()
        compose.onNodeWithTag("autostart-myproject").assertIsOn()

        // Log shows its output, and a second tap folds it away again.
        tapInDeck("log-myproject")
        waitForText("line one\nline two")
        compose.onNodeWithTag("log-myproject").assertTextEquals("HIDE LOG")
        tapInDeck("log-myproject")
        waitUntil { compose.onAllNodes(hasTestTag("output-myproject")).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("log-myproject").assertTextEquals("LOG")
        // Another action's output replaces the log, so Log fetches it again rather than folding.
        tapInDeck("log-myproject")
        waitForText("line one\nline two")
        tapInDeck("restart-myproject")
        waitIdle()
        compose.onNodeWithTag("log-myproject").assertTextEquals("LOG")

        // A waiting folder shows its terminal and the answer buttons.
        showInDeck("feed-waiting-one")
        waitForText("Do you trust the files in this folder?", substring = true)
        tapInDeck("key-y-waiting-one")
        waitUntil { "waiting-one key y" in agent.actions }
        waitIdle()

        // New node: clone owner/repo.
        tapInDeck("claude-new-node")
        tapInDeck("claude-kind-clone")
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("claude-create-input"))
        type("claude-create-input", "owner/newrepo")
        tapInDeck("claude-create")
        waitUntil { "newrepo create clone" in agent.actions }
        waitForTag("claude-create-output")
        showInDeck("folder-newrepo")

        // Agent update.
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("claude-check-update"))
        compose.onNodeWithTag("claude-check-update").performClick()
        waitForText("Update to 1.1.0")
        // A slow restart: the agent still answers as 1.0.0 twice; the app keeps asking instead of showing 1.0.0.
        agent.staleInfoAfterUpdate = 2
        compose.onNodeWithTag("claude-update").performClick()
        waitUntil { agent.updates == 1 }
        // The screen is rebuilt while the agent restarts (rotation, the app recreated): the update still finishes,
        // instead of staying on "Restarting…" with the old version shown.
        recreate()
        waitForText("Now running agent 1.1.0.", timeoutMs = 30_000)
        assertEquals(0, agent.staleInfoAfterUpdate)
        waitForText("Agent 1.1.0 · API v1")
        // The result shows under the button, not only in a snackbar.
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("claude-check-update"))
        compose.onNodeWithTag("claude-check-update").performClick()
        waitForText("Agent 1.1.0 is up to date.")
        compose.onNodeWithTag("claude-update-status").assertTextEquals("Agent 1.1.0 is up to date.")
        assertTrue(agent.refused.isEmpty())
    }

    @Test
    fun revokedPhoneIsAskedToPairAgain() {
        addAndPair()

        // The pairing survives a restart (the secret is in the Keystore-encrypted store).
        launch()
        waitForText("Workstation")
        compose.onNodeWithText("Workstation").performClick()
        waitForText("Agent 1.0.0 · API v1")

        // `claude-rc devices revoke` on the PC.
        // An agent older than 1.1.0 has no stats: the card goes away instead of showing an error.
        agent.hasStats = false
        compose.onNodeWithTag("claude-refresh").performClick()
        waitUntil { compose.onAllNodes(hasTestTag("host-health")).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("claude-error").assertDoesNotExist()

        agent.devices.clear()
        compose.onNodeWithTag("claude-refresh").performClick()
        waitForText("This PC doesn't know this phone any more", substring = true)
        tapInDeck("claude-repair")

        agent.pairingCode = "654321"
        waitForText("Pairing code (only to pair again)")
        type("field-pair-code", "654321")
        tap("save")
        waitUntil { agent.devices.size == 1 }
        // Back on the deck, working again with the new secret.
        waitForText("Agent 1.0.0 · API v1")
    }
}
