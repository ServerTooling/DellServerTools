package com.lilayam.dellservertools.e2e

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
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

    private fun tapInDeck(tag: String) = deckTap(tag)

    private fun showInDeck(tag: String) = deckShow(tag)

    /** Waits until no folder shows WORKING, i.e. every action's answer has been shown (buttons are enabled again). */
    private fun waitIdle() = waitUntil { compose.onAllNodes(androidx.compose.ui.test.hasText("WORKING")).fetchSemanticsNodes().isEmpty() }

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

        // An older agent (no folder preferences): Now opens first, and Folders lists every folder.
        waitForDeck()
        waitForTag("needs-you-folder-waiting-one")
        showInDeck("claude-agent-version")
        waitForText("Agent 1.0.0 · API v1")
        compose.onNodeWithText("New sessions: model Sonnet 5.5 · effort high").assertExists()

        // PC health on System: meters, uptime and headroom (waiting-one runs, at 2 GiB; 80 % of 24 GiB free fits 9 more).
        waitForTag("host-health")
        compose.onNodeWithTag("meter-cpu-detail").assertTextEquals("12% · 16 cores · load 0.52 0.40 0.31")
        compose.onNodeWithTag("meter-ram-detail").assertTextEquals("8.0 GB of 32 GB · 24 GB free")
        compose.onNodeWithTag("meter-disk-detail").assertTextEquals("256 GB of 1.0 TB · 768 GB free · ~/repos")
        compose.onNodeWithTag("host-uptime").assertTextContains("PC up 1d 1h", substring = true)
        compose.onNodeWithTag("host-headroom").assertTextEquals("1 running · room for ~9 more at 2.0 GB each (by RAM)")
        compose.onNodeWithTag("host-folders").assertTextEquals("Folders 10 GB · worktrees 7.5 GB in 6")

        // The older agent has no Hide, Show or pin: one list of every folder.
        deckTab("folders")
        waitForTag("folder-myproject")
        assertTrue(!hasTag("folders-tabs"))
        assertTrue(!hasTag("folder-menu-myproject"))

        // Folder disk use; tapping it lists the worktrees, biggest first, the stale one last.
        openDeckFolder("myproject")
        showInDeck("disk-myproject")
        compose.onNodeWithTag("disk-myproject").assertTextContains("Disk 10 GB · 6 worktrees 7.5 GB · 1 prunable · clean up?", substring = true)
        tapInDeck("disk-myproject")
        showInDeck("worktrees-myproject")
        compose.onNodeWithText("fix-1 · 1.5 GB · .claude/worktrees/agent-1").assertExists()
        compose.onNodeWithText("fix-6 · gone · .claude/worktrees/agent-6").assertExists()
        showInDeck("health-myproject")
        waitForText("OFFLINE")

        // Start: the folder turns Online and offers the session link.
        tapInDeck("start-myproject")
        waitUntil { "myproject start" in agent.actions }
        waitIdle()
        showInDeck("open-myproject")
        waitForText("ONLINE")
        compose.onNodeWithTag("open-myproject").assertTextEquals("Open session ↗")

        // Its conversation archived: still Online, and the button says it starts a new conversation.
        agent.endSession("myproject")
        compose.onNodeWithTag("claude-refresh").assertDoesNotExist()  // the folder's page has no refresh: the deck's own poll does it
        waitForText("New session +", timeoutMs = 40_000)
        compose.onNodeWithTag("open-myproject").assertTextEquals("New session +")
        // The refresh also read what the now-running session uses, and its age.
        showInDeck("stats-myproject")
        compose.onNodeWithTag("stats-myproject").assertTextEquals("CPU 0.3% · RAM 2.0 GB · 42 procs · up 2h 5m")

        // Auto start on reboot, in the folder's menu.
        deckGo("autostart-myproject")
        compose.onNodeWithTag("autostart-myproject").assertIsOff()
        tapInDeck("autostart-myproject")
        waitUntil { "myproject autostart true" in agent.actions }
        waitIdle()
        deckGo("autostart-myproject")
        compose.onNodeWithTag("autostart-myproject").assertIsOn()

        // Log shows its output, and a second tap folds it away again.
        tapInDeck("log-myproject")
        waitForText("line one\nline two")
        deckGo("log-myproject")
        compose.onNodeWithTag("log-myproject").assertTextEquals("Hide log")
        tapInDeck("log-myproject")
        waitUntil { compose.onAllNodes(hasTestTag("output-myproject")).fetchSemanticsNodes().isEmpty() }
        deckGo("log-myproject")
        compose.onNodeWithTag("log-myproject").assertTextEquals("Show full log")
        // Another action's output replaces the log, so Log fetches it again rather than folding.
        tapInDeck("log-myproject")
        waitForText("line one\nline two")
        tapInDeck("restart-myproject")
        waitIdle()
        deckGo("log-myproject")
        compose.onNodeWithTag("log-myproject").assertTextEquals("Show full log")

        // A waiting folder shows its terminal and the answer buttons.
        openDeckFolder("waiting-one")
        showInDeck("feed-waiting-one")
        waitForText("Do you trust the files in this folder?", substring = true)
        tapInDeck("key-y-waiting-one")
        waitUntil { "waiting-one key y" in agent.actions }
        waitIdle()

        // New folder: clone owner/repo.
        tapInDeck("claude-new-node")
        tapInDeck("claude-kind-clone")
        type("claude-create-input", "owner/newrepo")
        tapInDeck("claude-create")
        waitUntil { "newrepo create clone" in agent.actions }
        waitForTag("claude-create-output")
        tapInDeck("claude-new-close")
        showInDeck("folder-newrepo")

        // Agent update, on System.
        deckGo("claude-check-update")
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
        deckGo("claude-check-update")
        compose.onNodeWithTag("claude-check-update").performClick()
        waitForText("Agent 1.1.0 is up to date.")
        compose.onNodeWithTag("claude-update-status").assertTextEquals("Agent 1.1.0 is up to date.")
        assertTrue(agent.refused.isEmpty())
    }

    @Test
    fun trustQuestionAfterStartIsBroughtIntoView() {
        addAndPair()
        agent.asksTrustOnStart += "myproject"
        compose.onNodeWithText("Workstation").performClick()
        openDeckFolder("myproject")

        // Start sits in the Details card, below the top of the page; the trust question shows up after it.
        tapInDeck("start-myproject")
        waitUntil { "myproject start" in agent.actions }
        waitForTag("key-y-myproject")
        // The answer card was put above what was on screen: the page scrolls up to it rather than leaving it out of sight.
        waitUntil { runCatching { compose.onNodeWithTag("key-y-myproject").assertIsDisplayed() }.isSuccess }
        compose.onNodeWithTag("health-myproject").assertIsDisplayed()

        // The same keys sit under the terminal feed, where the question is read.
        tapInDeck("feed-key-y-myproject")
        waitUntil { "myproject key y" in agent.actions }
        waitUntil { compose.onAllNodes(hasTestTag("feed-key-y-myproject")).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun noPollingFromAnotherAppAndARefreshOnReturn() {
        addAndPair()
        compose.onNodeWithText("Workstation").performClick()
        waitForDeck()
        waitForTag("needs-you-folder-waiting-one")
        waitUntil { agent.folderReads.get() > 0 }
        val before = agent.folderReads.get()

        leaveAndReturn {
            // In another app Android blocks this app's network (lookups answer "no address"), so a poll then could
            // only fail, and its "Can't reach the PC" was what the user found on coming back. Three ticks pass: none.
            compose.mainClock.advanceTimeBy(95_000)
            Thread.sleep(300)
            assertEquals(before, agent.folderReads.get())
        }
        // Back: read again at once, not at the next 30 s tick.
        waitUntil(timeoutMs = 5_000) { agent.folderReads.get() > before }
        compose.onNodeWithTag("claude-error").assertDoesNotExist()
    }

    @Test
    fun revokedPhoneIsAskedToPairAgain() {
        addAndPair()

        // The pairing survives a restart (the secret is in the Keystore-encrypted store).
        launch()
        waitForText("Workstation")
        compose.onNodeWithText("Workstation").performClick()
        waitForDeck()
        showInDeck("claude-agent-version")
        waitForText("Agent 1.0.0 · API v1")

        // `benchyard-agent devices revoke` on the PC.
        // An agent older than 1.1.0 has no stats: the card goes away instead of showing an error.
        agent.hasStats = false
        deckTab("system")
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
        waitForDeck()
        showInDeck("claude-agent-version")
        waitForText("Agent 1.0.0 · API v1")
    }
}
