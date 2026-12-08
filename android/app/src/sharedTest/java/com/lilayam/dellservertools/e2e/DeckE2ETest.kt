package com.lilayam.dellservertools.e2e

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Control Deck's three pages (Now, Folders, System) and the folder page, with the folder choice kept on the PC
 * (`folder_prefs`): all clear, first-time choice, Show / Hide / pin, 100+ hidden folders, sessions in hidden folders.
 * The older-agent and check-failed cases are in ClaudeHostE2ETest and ClaudeAlertsCheckFailsE2ETest.
 */
@RunWith(AndroidJUnit4::class)
class DeckE2ETest : E2ETest() {
    private lateinit var agent: FakeClaudeHost

    @Before
    fun startAgent() {
        agent = FakeClaudeHost().apply { hasFolderPrefs = true }
    }

    @After
    fun stopAgent() = agent.close()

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

    private fun press(tag: String) {
        deckGo(tag)
        compose.onNodeWithTag(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
    }

    private fun configured(vararg shown: String) {
        agent.prefsConfigured = true
        agent.shown.addAll(shown)
    }

    @Test
    fun nowSaysAllClearWhenNothingWaits() {
        configured("myproject")
        agent.setHealth("waiting-one", "down")
        agent.hasSessionState = true
        pairAndOpen()
        waitForTag("needs-you-none")
        assertFalse(hasTag("needs-you"))
        assertFalse(hasTag("needs-you-unknown"))
        compose.onNodeWithTag("needs-you-none").assertIsDisplayed()
        // The pinned-folders area explains itself instead of staying empty.
        waitForTag("fav-empty")
    }

    @Test
    fun foldersHideShowAndPinAreKeptOnThePc() {
        configured("myproject")
        agent.hasSessionState = true
        pairAndOpen()

        deckTab("folders")
        waitForTag("folders-tabs")
        waitForTag("folder-myproject")
        assertFalse(hasTag("folder-waiting-one"))
        // The hidden one is on the other tab, and Show moves it across.
        press("folders-tab-hidden")
        waitForTag("show-waiting-one")
        press("show-waiting-one")
        waitUntil { "waiting-one" in agent.shown }
        press("folders-tab-mine")
        waitForTag("folder-waiting-one")

        // Pin from the row's menu: it becomes a favourite on Now.
        press("folder-menu-myproject")
        press("pin-myproject")
        waitUntil { "myproject" in agent.pinned }
        deckTab("now")
        waitForTag("fav-myproject")

        // Hide from the folder's own menu: back to the list, and the folder is gone from My folders.
        openDeckFolder("myproject")
        deckGo("hide-myproject")
        compose.onNodeWithTag("hide-myproject").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitUntil { "myproject" !in agent.shown }
        assertFalse("hiding unpins", "myproject" in agent.pinned)
        waitForTag("folders-tabs")
        assertFalse(hasTag("folder-myproject"))
    }

    @Test
    fun firstTimeFoldersWithRecentUseStartShownAndTheRestHidden() {
        agent.addFolder("recent-one", lastUsed = System.currentTimeMillis() / 1000 - 3600)
        agent.addFolders(3)
        pairAndOpen()
        // hasTag syncs with the UI, which lets the screen's own loading (and its first-time choice) run.
        waitUntil { hasTag("deck-bar") && agent.prefsConfigured }
        assertTrue("recent-one" in agent.shown)
        assertFalse("proj-001" in agent.shown)
        deckTab("folders")
        waitForTag("folder-recent-one")
        assertFalse(hasTag("folder-proj-001"))
    }

    @Test
    fun aHundredHiddenFoldersAreReachableByScrollingAndSearch() {
        agent.addFolders(130)
        configured("myproject")
        pairAndOpen()
        deckTab("folders")
        waitForTag("folders-tab-hidden")
        press("folders-tab-hidden")
        waitForTag("folder-proj-001")
        val list = compose.onNodeWithTag("claude-folders")
        list.performScrollToNode(hasTestTag("folder-proj-130"))
        waitForTag("folder-proj-130")
        // The search narrows the same list.
        compose.onNodeWithTag("folders-search").performTextInput("proj-077")
        waitForTag("folder-proj-077")
        waitUntil { !hasTag("folder-proj-001") }
    }

    @Test
    fun sessionsInHiddenFoldersStillShowOnNow() {
        configured("myproject")
        agent.hasSessionState = true
        agent.startRemoteControl("waiting-one")
        agent.liveSessions += FakeClaudeHost.Live("s1", "waiting-one", "Fix the login bug", "needs_you", "permission",
            "Bash: npm test", System.currentTimeMillis() / 1000.0 - 60)
        pairAndOpen()
        waitForTag("needs-you-s1")
        assertFalse("the folder stays hidden", "waiting-one" in agent.shown)
        deckTab("folders")
        waitForTag("folder-myproject")
        assertFalse(hasTag("folder-waiting-one"))
    }

    @Test
    fun homeIsAlwaysInReachAndSystemKeepsTheTools() {
        configured("myproject")
        agent.hasChat = true
        agent.hasSessions = true
        agent.assistant.enabled = true
        agent.hasMemory = true
        agent.hasSearch = true
        pairAndOpen()
        for (tag in listOf("home-open", "home-speak", "home-quick")) deckGo(tag)
        deckTab("system")
        for (tag in listOf("host-health", "open-memory", "remember-this", "open-search", "claude-agent-version", "home-connections")) deckGo(tag)
    }
}
