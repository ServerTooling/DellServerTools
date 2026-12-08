package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.DeckTest.go
import com.lilayam.dellservertools.desktop.claude.DeckTest.has
import com.lilayam.dellservertools.desktop.claude.DeckTest.openFolder
import com.lilayam.dellservertools.desktop.claude.DeckTest.tab
import com.lilayam.dellservertools.desktop.claude.DeckTest.tap
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Control Deck's pages (Now, Folders, System, an opened folder) on Windows, with the folder choice kept on the PC:
 * all clear, a failed check, first-time choice, Show / Hide / pin, 100+ hidden folders, an older agent, hidden-folder
 * sessions, and Home without Speak.
 */
@OptIn(ExperimentalTestApi::class)
class DeckUiTest {
    private fun ComposeUiTest.pair(agent: FakeClaudeHost): Services {
        val s = Services.open(Files.createTempDirectory("dst-deck").toFile())
        setContent { App(s) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        pollUntil("the deck menu") { onNodeWithTag("deck-menu").assertIsDisplayed(); true }
        return s
    }

    private fun agent() = FakeClaudeHost().apply { hasFolderPrefs = true }

    private fun FakeClaudeHost.configured(vararg names: String) {
        prefsConfigured = true
        shown.addAll(names)
    }

    @Test
    fun `Now says all clear when nothing waits`() = runComposeUiTest {
        agent().use { a ->
            a.configured("myproject")
            a.setHealth("waiting-one", "down")
            a.hasSessionState = true
            pair(a)
            pollUntil("all clear") { onNodeWithTag("needs-you-none").assertIsDisplayed(); true }
            assertFalse(has("needs-you"))
            assertFalse(has("needs-you-unknown"))
        }
    }

    @Test
    fun `a failed check is said so and never shows all clear`() = runComposeUiTest {
        agent().use { a ->
            a.configured("myproject")
            a.setHealth("waiting-one", "down")
            a.hasSessionState = true
            a.liveStateAnswer = 500 to """{"error": "internal", "code": "internal"}"""
            pair(a)
            pollUntil("the failure") { onNodeWithTag("needs-you-unknown").assertIsDisplayed(); true }
            assertFalse(has("needs-you-none"))
            a.liveStateAnswer = null
            onNodeWithTag("needs-you-retry").performClick()
            pollUntil("all clear once the check works") { onNodeWithTag("needs-you-none").assertIsDisplayed(); true }
            assertFalse(has("needs-you-unknown"))
        }
    }

    @Test
    fun `Show Hide and pin are kept on the PC`() = runComposeUiTest {
        agent().use { a ->
            a.configured("myproject")
            a.hasSessionState = true
            pair(a)
            tab("folders")
            pollUntil("my folders, once the PC has told which are shown") { has("folders-tabs") && has("folder-myproject") }
            assertFalse(has("folder-waiting-one"))
            onNodeWithTag("folders-tab-hidden").performClick()
            pollUntil("Show") { has("show-waiting-one") }
            onNodeWithTag("show-waiting-one").performClick()
            pollUntil("shown on the PC") { "waiting-one" in a.shown }
            onNodeWithTag("folders-tab-mine").performClick()
            pollUntil("moved to My folders") { has("folder-waiting-one") }

            tap("folder-menu-myproject")
            tap("pin-myproject")
            pollUntil("pinned on the PC") { "myproject" in a.pinned }
            tab("now")
            pollUntil("a favourite") { has("fav-myproject") }

            openFolder("myproject")
            tap("hide-myproject")
            pollUntil("hidden on the PC") { "myproject" !in a.shown }
            assertFalse("myproject" in a.pinned)
            pollUntil("back at the list") { has("folders-tabs") }
            assertFalse(has("folder-myproject"))
        }
    }

    @Test
    fun `first time folders in use start shown and the rest hidden`() = runComposeUiTest {
        agent().use { a ->
            a.addFolder("recent-one", lastUsed = System.currentTimeMillis() / 1000 - 3600)
            a.addFolders(3)
            pair(a)
            pollUntil("the first-time choice") { a.prefsConfigured }
            assertTrue("recent-one" in a.shown)
            assertFalse("proj-001" in a.shown)
            tab("folders")
            pollUntil("recent-one listed") { has("folder-recent-one") }
            assertFalse(has("folder-proj-001"))
        }
    }

    @Test
    fun `a hundred hidden folders are reachable by scrolling and search`() = runComposeUiTest {
        agent().use { a ->
            a.addFolders(130)
            a.configured("myproject")
            pair(a)
            tab("folders")
            pollUntil("Hidden tab") { has("folders-tab-hidden") }
            onNodeWithTag("folders-tab-hidden").performClick()
            pollUntil("the hidden list") { has("folder-proj-001") }
            pollUntil("the last folder by scrolling") {
                onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("folder-proj-130"))
                has("folder-proj-130")
            }
            onNodeWithTag("folders-search").performTextInput("proj-077")
            pollUntil("the search result") { has("folder-proj-077") && !has("folder-proj-001") }
        }
    }

    @Test
    fun `an older agent lists every folder with no Hide Show or pin`() = runComposeUiTest {
        FakeClaudeHost().use { a ->
            pair(a)
            tab("folders")
            pollUntil("the folders") { has("folder-myproject") && has("folder-waiting-one") }
            assertFalse(has("folders-tabs"))
            assertFalse(has("folder-menu-myproject"))
        }
    }

    @Test
    fun `sessions in hidden folders still show under Needs you`() = runComposeUiTest {
        agent().use { a ->
            a.configured("myproject")
            a.hasSessionState = true
            a.startRemoteControl("waiting-one")
            a.liveSessions += FakeClaudeHost.Live("s1", "waiting-one", "Fix the login bug", "needs_you", "permission",
                "Bash: npm test", System.currentTimeMillis() / 1000.0 - 60)
            pair(a)
            pollUntil("the waiting session") { has("needs-you-s1") }
            assertFalse("waiting-one" in a.shown)
        }
    }

    @Test
    fun `Home has Open and Quick question but no Speak, and System keeps the tools`() = runComposeUiTest {
        agent().use { a ->
            a.configured("myproject")
            a.hasChat = true
            a.hasSessions = true
            a.assistant.enabled = true
            a.hasMemory = true
            a.hasSearch = true
            pair(a)
            go("home-open")
            go("home-quick")
            assertFalse(has("home-speak"))
            for (tag in listOf("host-health", "open-memory", "remember-this", "open-search", "claude-agent-version", "home-connections")) go(tag)
        }
    }
}
