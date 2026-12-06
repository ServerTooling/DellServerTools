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
    private fun ComposeUiTest.shows(tag: String) =
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag(tag).assertIsDisplayed() }.isSuccess }

    private fun ComposeUiTest.absent(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty()

    private fun ComposeUiTest.pair(s: Services, agent: FakeClaudeHost, alerts: NeedsYouPoller? = null) {
        setContent { App(s, alerts = alerts) }
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        shows("claude-folders")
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
            onNodeWithText("NEEDS YOU [2]").assertIsDisplayed()
            onNodeWithText("PERMISSION · Bash: npm test").assertIsDisplayed()
            onNodeWithText("myproject · waiting 5m").assertIsDisplayed()
            shows("needs-you-open-s1")
            onNodeWithText("QUESTION · Which branch?").assertIsDisplayed()
            assertTrue(absent("needs-you-open-t1"))
            assertTrue(absent("needs-you-w1"))

            agent.liveSessions.clear()
            onNodeWithTag("claude-refresh").performClick()
            shows("needs-you-none")
        }
    }

    @Test
    fun `an older agent shows neither`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            pair(s, agent)
            shows("claude-agent-version")
            waitForIdle()
            assertTrue(absent("needs-you"))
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
                shows("claude-folders")
                shows("needs-you-t1")
            }
        } finally {
            scope.cancel()
        }
    }
}
