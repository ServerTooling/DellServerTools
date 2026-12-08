package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Control Deck's API-key warning and "Needs you" panel, and a tray click opening the deck, against FakeClaudeHost. */
@OptIn(ExperimentalTestApi::class)
class ClaudeAlertsUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag to show") { onNodeWithTag(tag).assertIsDisplayed(); true }

    private fun ComposeUiTest.absent(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty()

    private fun ComposeUiTest.pair(
        s: Services,
        agent: FakeClaudeHost,
        alerts: NeedsYouPoller? = null,
        windowShown: androidx.compose.runtime.State<Boolean> = androidx.compose.runtime.mutableStateOf(true),
    ) {
        setContent { App(s, alerts = alerts, windowShown = windowShown.value) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        shows("deck-menu")
    }

    @Test
    fun `the deck warns about an API key and lists the sessions that need you`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.apiKeyPresent = true
            agent.hasSessionState = true
            agent.startRemoteControl("myproject")
            agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission",
                "Bash: npm test", System.currentTimeMillis() / 1000.0 - 300)
            agent.liveSessions += FakeClaudeHost.Live("t1", null, "scratch", "needs_you", "question", "Which branch?", null)
            agent.liveSessions += FakeClaudeHost.Live("w1", "waiting-one", "Busy one", "working")
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pair(s, agent)

            shows("claude-api-key-warning")
            shows("needs-you-s1")
            onNodeWithText("NEEDS YOU  3").assertIsDisplayed()
            onNodeWithText("Permission · Bash: npm test").assertIsDisplayed()
            onNodeWithText("myproject · waiting 5m").assertIsDisplayed()
            shows("needs-you-open-s1")
            onNodeWithText("Question · Which branch?").assertIsDisplayed()
            assertTrue(absent("needs-you-open-t1"))
            assertTrue(absent("needs-you-w1"))

            agent.liveSessions.clear()
            onNodeWithTag("claude-refresh").performClick()
            // Only the folder whose terminal still asks is left; all clear is its own test (DeckUiTest).
            pollUntil("the answered sessions to go") { absent("needs-you-s1") && absent("needs-you-t1") }
            shows("needs-you-folder-waiting-one")
        }
    }

    @Test
    fun `an alert arriving above the open deck shows without scrolling`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pair(s, agent)
            // The agent's version is on System: once it shows, the PC has answered.
            with(DeckTest) { go("claude-agent-version"); tab("now") }
            agent.hasSessionState = true
            onNodeWithTag("claude-refresh").performClick()
            // The folder whose terminal asks is still waiting, so the panel is not all clear.
            shows("needs-you-folder-waiting-one")
            agent.apiKeyPresent = true
            onNodeWithTag("claude-refresh").performClick()
            shows("claude-api-key-warning")
        }
    }

    @Test
    fun `an older agent shows neither`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pair(s, agent)
            with(DeckTest) { go("claude-agent-version"); tab("now") }
            waitForIdle()
            // No session state: only the folder whose terminal asks is listed, never an all clear.
            assertTrue(absent("needs-you-s1"))
            assertTrue(absent("needs-you-none"))
            assertTrue(absent("claude-api-key-warning"))
            assertEquals(0, agent.liveReads)
        }
    }

    @Test
    fun `a tray click on an alert without a link opens that PC's Control Deck`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            FakeClaudeHost().use { agent ->
                agent.hasSessionState = true
                val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
                val alerts = NeedsYouPoller(scope, hosts = { NeedsYouPoller.pairedHosts(s) }, notify = {})
                pair(s, agent, alerts)
                onNodeWithTag("back").performClick()
                shows("addLinuxPc")
                // A session starts waiting while the app shows something else: the tray announces it.
                agent.liveSessions += FakeClaudeHost.Live("t1", null, "scratch", "needs_you", "question", "Which branch?", null)
                alerts.pollOnce()
                assertEquals("scratch needs you", alerts.lastAlert?.title)
                runOnIdle { assertTrue(!alerts.openLast { false }) }
                shows("deck-menu")
                shows("needs-you-t1")
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a minimized window's deck doesn't silence the tray, a shown one does`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            FakeClaudeHost().use { agent ->
                agent.hasSessionState = true
                val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
                val shownAlerts = java.util.concurrent.CopyOnWriteArrayList<DesktopAlert>()
                val alerts = NeedsYouPoller(scope, hosts = { NeedsYouPoller.pairedHosts(s) }, notify = { shownAlerts += it })
                val windowShown = androidx.compose.runtime.mutableStateOf(false)
                agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1.0)
                pair(s, agent, alerts, windowShown)
                // Minimized: the deck loaded the wait, but nobody saw it, so the tray announces it.
                shows("needs-you-s1")
                waitForIdle()
                alerts.pollOnce()
                assertEquals(listOf("Fix the login bug needs you"), shownAlerts.map { it.title })

                // Restored: a new wait the deck shows counts as seen.
                agent.liveSessions += FakeClaudeHost.Live("s2", "myproject", "Other", "needs_you", "input", null, 2.0)
                windowShown.value = true
                onNodeWithTag("claude-refresh").performClick()
                shows("needs-you-s2")
                waitForIdle()
                alerts.pollOnce()
                assertEquals(listOf("Fix the login bug needs you"), shownAlerts.map { it.title })
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `opening the deck while the check fails keeps the tray's record`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            FakeClaudeHost().use { agent ->
                agent.hasSessionState = true
                val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
                val shownAlerts = java.util.concurrent.CopyOnWriteArrayList<DesktopAlert>()
                val alerts = NeedsYouPoller(scope, hosts = { NeedsYouPoller.pairedHosts(s) }, notify = { shownAlerts += it })
                pair(s, agent, alerts)
                onNodeWithTag("back").performClick()
                shows("addLinuxPc")
                agent.liveSessions += FakeClaudeHost.Live("t1", null, "scratch", "needs_you", "question", "Which branch?", null)
                alerts.pollOnce()
                assertEquals(1, shownAlerts.size)

                // The deck opens while sessions/state fails: unknown, not "nobody waits".
                agent.liveStateAnswer = 500 to """{"error": "internal", "code": "internal"}"""
                runOnIdle { alerts.openLast { false } }
                shows("needs-you-unknown")
                waitForIdle()
                assertTrue(absent("needs-you-none"))
                agent.liveStateAnswer = null
                onNodeWithTag("back").performClick()
                shows("addLinuxPc")
                alerts.pollOnce()
                // The tray still knew about t1: not announced twice.
                assertEquals(1, shownAlerts.size)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a click on the alert of an in-app chat opens that chat, a gone session the deck`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            FakeClaudeHost().use { agent ->
                agent.hasChat = true
                agent.hasSessions = true
                agent.hasSessionState = true
                val chat = agent.chat.start("myproject", false)
                val session = chat.getString("session")
                val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
                val shownAlerts = java.util.concurrent.CopyOnWriteArrayList<DesktopAlert>()
                val alerts = NeedsYouPoller(scope, hosts = { NeedsYouPoller.pairedHosts(s) }, notify = { shownAlerts += it })
                pair(s, agent, alerts)
                onNodeWithTag("back").performClick()
                shows("addLinuxPc")
                agent.liveSessions += FakeClaudeHost.Live(session, "myproject", "Fix the login bug", "needs_you", "question", "Which branch?", 5.0)
                alerts.pollOnce()
                assertEquals(1, shownAlerts.size)
                runOnIdle { assertTrue(!alerts.openLast { error("an in-app chat has no link") }) }
                shows("chat-input")
                assertEquals(listOf(chat.getString("id")), agent.starts.map { org.json.JSONObject(it).getString("chat") })
                onNodeWithTag("back").performClick()
                shows("deck-menu")

                // A session that is gone: the deck, and nothing is started.
                onNodeWithTag("back").performClick()
                shows("addLinuxPc")
                agent.liveSessions += FakeClaudeHost.Live("00000000-0000-4000-8000-ffffffffffff", "myproject", "Gone", "needs_you", "input", null, 6.0)
                alerts.pollOnce()
                runOnIdle { alerts.openLast { false } }
                shows("deck-menu")
                waitForIdle()
                Thread.sleep(500)
                waitForIdle()
                assertTrue(absent("chat-input"))
                assertEquals(1, agent.starts.size)
            }
        } finally {
            scope.cancel()
        }
    }
}
