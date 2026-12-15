package com.lilayam.dellservertools.desktop.logs

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Logs screen: reached from Servers, off at first, a bad URL explained, saved settings shown as sending. */
@OptIn(ExperimentalTestApi::class)
class LogsUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag to show") { onNodeWithTag(tag).assertIsDisplayed(); true }

    @AfterTest
    fun tearDown() = AppLog.reset()

    @Test
    fun `set up Loki from the Logs screen`() = runComposeUiTest {
        val s = Services.open(Files.createTempDirectory("dst-logs-ui").toFile())
        setContent { App(s) }
        shows("open-logs")
        onNodeWithTag("open-logs").performClick()
        shows("logs-status")
        onNodeWithTag("logs-computer-badge").assertTextContains("OFF")

        onNodeWithTag("logs-url").performTextInput("http://logs.example.org")
        onNodeWithTag("logs-token").performTextInput("glc_example-token")
        onNodeWithTag("logs-save").performClick()
        shows("logs-form-error")
        onNodeWithTag("logs-form-error").assertTextContains("https://", substring = true)

        // Local Loki over plain http is allowed (as on Android); nothing listens there, so the send reports it.
        onNodeWithTag("logs-url").performTextInput("")
        s.logs.store.save(com.lilayam.dellservertools.core.logs.LokiSettings("http://127.0.0.1:9", "", "glc_example-token"))
        s.logs.spool.append(com.lilayam.dellservertools.core.logs.LogEntry(1, com.lilayam.dellservertools.core.logs.LogLevel.ERROR, "test", "a line"))
        onNodeWithTag("back").performClick()
        onNodeWithTag("open-logs").performClick()
        shows("logs-send-now")
        onNodeWithTag("logs-send-now").performClick()
        pollUntil("send result") { onNodeWithTag("logs-message").assertIsDisplayed(); true }
        onNodeWithTag("logs-message").assertTextContains("Loki could not be reached.")
        onNodeWithTag("logs-computer-badge").assertTextContains("ERROR")
        assertEquals("Loki could not be reached.", s.logs.store.lastError)
    }
}
