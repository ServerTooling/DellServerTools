package com.lilayam.dellservertools.e2e

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import com.lilayam.dellservertools.testing.FakeLoki
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Logs screen: Grafana Loki set up once on the phone sends the app's own log (errors the user saw) and passes the
 * same settings to each paired Linux PC's agent. The token never shows again and never appears in a line.
 */
@RunWith(AndroidJUnit4::class)
class LogsE2ETest : E2ETest() {
    private lateinit var loki: FakeLoki
    private lateinit var agent: FakeClaudeHost

    @Before
    fun start() {
        loki = FakeLoki()
        agent = FakeClaudeHost().apply { hasLogs = true }
    }

    @After
    fun stop() {
        loki.close()
        agent.close()
    }

    private fun pairPc(port: Int = agent.port, expectOnline: Boolean = true) {
        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "Workstation")
        type("field-host", "127.0.0.1")
        type("field-port", port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        if (expectOnline) waitForText("Online")
    }

    private fun openLogs() {
        waitForTag("open-logs")
        compose.onNodeWithTag("open-logs").performClick()
        waitForTag("logs-list")
    }

    private fun fill(url: String, user: String, token: String) {
        type("logs-url", url, replace = true)
        type("logs-user", user, replace = true)
        type("logs-token", token, replace = true)
        tap("logs-save")
    }

    @Test
    fun offAtFirstAndABadUrlIsRefused() {
        launch()
        openLogs()
        compose.onNodeWithTag("logs-phone-badge").assertTextContains("OFF")
        fill("ftp://logs.example.org", "1", "glc_x")
        waitForTag("logs-form-error")
        compose.onNodeWithTag("logs-form-error").assertTextContains("Loki URL", substring = true)
        fill("http://logs.example.org", "1", "glc_x")
        waitForText("The Loki URL must start with https://.")
        assertTrue(loki.pushes.isEmpty())
    }

    @Test
    fun savingSendsTheAppLogAndSetsUpEveryPc() {
        launch()
        pairPc()
        openLogs()
        waitForText("Not sending logs")
        fill(loki.url, "123456", "glc_test_token")
        waitUntil { loki.lines().any { it.contains("Logs to Grafana Loki turned on") } }
        val push = loki.pushes.first()
        assertEquals("/loki/api/v1/push", push.path)
        assertEquals("Basic " + Base64.getEncoder().encodeToString("123456:glc_test_token".toByteArray()), push.authorization)
        val labels = push.body.getJSONArray("streams").getJSONObject(0).getJSONObject("stream")
        assertEquals("dellservertools-app", labels.getString("service"))
        // The PC got the same settings, token included, and says it is sending.
        waitUntil { agent.logsPosts.isNotEmpty() }
        val sent = agent.logsPosts.last()
        assertEquals(loki.url, sent.getString("url"))
        assertEquals("123456", sent.getString("user"))
        assertEquals("glc_test_token", sent.getString("token"))
        waitForText("Sending · last", substring = true)
        waitUntil { runCatching { compose.onNodeWithTag("logs-phone-badge").assertTextContains("SENDING") }.isSuccess }
        // The token is not shown again.
        compose.onNodeWithText("Saved; leave empty to keep").assertExists()
        assertFalse(loki.lines().any { it.contains("glc_test_token") })
    }

    @Test
    fun anErrorTheUserSawGoesToLoki() {
        launch()
        // Nothing listens on the agent's port once it is closed: pairing fails with an error on screen.
        val deadPort = agent.port
        agent.close()
        openLogs()
        fill(loki.url, "", "glc_test_token")
        waitUntil { loki.pushes.isNotEmpty() }
        assertEquals("Bearer glc_test_token", loki.pushes.first().authorization)
        pressBack()
        pairPc(deadPort, expectOnline = false)
        waitForText("Can't reach", substring = true)
        pressBack()
        openLogs()
        tap("logs-send-now")
        waitUntil { loki.lines().any { it.startsWith("[pairing]") } }
    }

    @Test
    fun aRefusedTokenIsShownAndAnOldAgentSaysSo() {
        agent.hasLogs = false
        launch()
        pairPc()
        openLogs()
        waitForText("Its agent is too old to send logs; update it")
        loki.status = 401
        fill(loki.url, "123456", "glc_wrong")
        waitForTag("logs-phone-error")
        compose.onNodeWithTag("logs-phone-error").assertTextContains("Loki refused the user or token (401).")
        assertTrue(agent.logsPosts.isEmpty())
    }

    @Test
    fun turningOffStopsThePcsToo() {
        launch()
        pairPc()
        openLogs()
        fill(loki.url, "123456", "glc_test_token")
        waitUntil { agent.logsConfig != null }
        tap("logs-off")
        waitUntil { agent.logsConfig == null }
        waitUntil { runCatching { compose.onNodeWithTag("logs-phone-badge").assertTextContains("OFF") }.isSuccess }
        waitForText("Not sending logs")
    }
}
