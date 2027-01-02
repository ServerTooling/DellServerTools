package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.MemoryTextStore
import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.DeckTest.openFolder
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.desktop.reminders.ReminderController
import com.lilayam.dellservertools.desktop.reminders.RemindersScreen
import com.lilayam.dellservertools.desktop.share.SharedText
import com.lilayam.dellservertools.testing.FakeClaudeHost
import com.lilayam.dellservertools.testing.ScriptedSpeech
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * Renders the screens the Android parity port added (Logs, mode picker, speak mode, Remember this, reminders) into
 * PNG files. Runs only when DECK_SHOTS_DIR names a folder, like [DeckScreenshotTest]. Names and folders are made up.
 */
@OptIn(ExperimentalTestApi::class)
class PortScreenshotTest {
    private val out: File? = System.getenv("DECK_SHOTS_DIR")?.takeIf { it.isNotBlank() }?.let { File(it).apply { mkdirs() } }

    private fun ComposeUiTest.shot(name: String) {
        waitForIdle()
        Thread.sleep(300)
        waitForIdle()
        // Dialogs are roots of their own: draw each over the window where it sits.
        val roots = onAllNodes(androidx.compose.ui.test.isRoot())
        val nodes = roots.fetchSemanticsNodes()
        val base = roots[0].captureToImage().toAwtImage()
        val img = java.awt.image.BufferedImage(base.width, base.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        nodes.indices.forEach { i ->
            val pic = roots[i].captureToImage().toAwtImage()
            val b = nodes[i].boundsInWindow
            g.drawImage(pic, b.left.toInt(), b.top.toInt(), null)
        }
        g.dispose()
        ImageIO.write(img, "png", File(out, "windows-$name.png"))
    }

    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag") { onNodeWithTag(tag).assertIsDisplayed(); true }

    private fun ComposeUiTest.pair(s: Services, a: FakeClaudeHost) {
        onNodeWithTag("addLinuxPc").performClick()
        onNodeWithTag("field:name").performTextInput("Workstation")
        onNodeWithTag("field:host").performTextInput("127.0.0.1")
        onNodeWithTag("field:port").performTextReplacement(a.port.toString())
        onNodeWithTag("field:pairCode").performTextInput("123456")
        onNodeWithTag("savePc").performClick()
        shows("deck-menu")
    }

    @Test
    fun `render the ported screens`() = runComposeUiTest {
        if (out == null) return@runComposeUiTest
        val speech = ScriptedSpeech(autoFinish = false)
        FakeClaudeHost().use { a ->
            a.hasChat = true
            a.hasSessions = true
            a.hasMemory = true
            a.hasLogs = true
            a.assistant.enabled = true
            val s = Services.open(Files.createTempDirectory("dst-port-shots").toFile())
            setContent { App(s, speechForTests = { speech.input to speech.output }) }
            pair(s, a)

            // Logs, set up and sending; the PC got the same settings.
            onNodeWithTag("back").performClick()
            shows("open-logs")
            shot("l0-servers-logs-button")
            s.logs.store.save(LokiSettings("https://logs-prod-000.grafana.net", "123456", "glc_example-token"))
            s.logs.store.noteResult(com.lilayam.dellservertools.core.logs.ShipResult(12, 0, null), System.currentTimeMillis())
            a.logsConfig = Triple("https://logs-prod-000.grafana.net", "123456", "glc_example-token")
            onNodeWithTag("open-logs").performClick()
            pollUntil("the PC row") { onNodeWithTag("logs-list").assertIsDisplayed(); s.profiles.value.isNotEmpty() }
            shows("logs-status")
            Thread.sleep(800)
            shot("l1-logs-sending")
            onNodeWithTag("back").performClick()

            // Remember this, from Send to.
            s.share.offer(SharedText("The staging database is rebuilt every Sunday at 02:00.", "staging-notes.txt"))
            shows("memory-share-target")
            shot("r1-remember-this")
            onNodeWithTag("memory-capture-save").performClick()
            shows("notice")
            shot("r2-saved-notice")

            // The deck: Speak on a folder and on Home.
            onNodeWithTag("open:Workstation").performClick()
            shows("deck-menu")
            with(DeckTest) { go("home-speak") }
            shot("s0-home-speak")
            with(DeckTest) { go("speak-myproject") }
            shot("s1-folder-chat-speak")

            // Typed chat with the mode picker, then speak mode.
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithTag("start-new").performClick()
            shows("chat-input")
            onNodeWithTag("chat-mode").performClick()
            shows("mode-sheet")
            shot("m1-mode-sheet")
            onNodeWithTag("mode-option-acceptEdits").performClick()
            pollUntil("mode") { a.chat.modes.isNotEmpty() }
            Thread.sleep(800)
            shot("m2-chat-mode-changed")

            onNodeWithTag("chat-speak").performClick()
            shows("speak-panel")
            shot("s2-speak-ready")
            onNodeWithTag("speak-mic").performClick()
            pollUntil("mic") { speech.input.listening }
            shot("s3-speak-listening")
            speech.input.say("Hi, hello, can you hear me?")
            pollUntil("speaking") { speech.output.speaking }
            shot("s4-speak-speaking")
            speech.output.finish()
            pollUntil("mic again") { speech.input.listening }
            speech.input.say("run the permission check")
            pollUntil("question") { speech.output.speaking && speech.output.current.orEmpty().startsWith("Claude wants") }
            speech.output.finish()
            shows("speak-yes")
            shot("s5-speak-needs-ok")
            onNodeWithTag("speak-yes").performClick()
            pollUntil("answered") { a.chat.answers.isNotEmpty() }
        }
        speech.close()
    }

    @Test
    fun `render reminders with the Task Scheduler wake-up`() = runComposeUiTest {
        if (out == null) return@runComposeUiTest
        val c = ReminderController(MemoryTextStore(), wake = { })
        setContent { RemindersScreen(c, onBack = {}) }
        shows("reminders-info")
        shot("t1-reminders-wake")
    }

    @Test
    fun `render check for updates and the quiet update`() = runComposeUiTest {
        if (out == null) return@runComposeUiTest
        val s = Services.open(Files.createTempDirectory("dst-shot-upd").toFile())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        var next: com.lilayam.dellservertools.desktop.update.WindowsRelease? = null
        val c = com.lilayam.dellservertools.desktop.update.UpdateController(scope, installed = "1.0.13", check = { next },
            download = { _, _, p -> p(0.42f); Thread.sleep(60_000) }, downloadDir = Files.createTempDirectory("dst-shot-dl").toFile())
        setContent { App(s, c) }
        onNodeWithTag("check-update").performClick()
        shows("update-message")
        shot("u1-up-to-date")
        next = com.lilayam.dellservertools.desktop.update.WindowsRelease(listOf(1, 0, 14), "windows-v1.0.14", "m", "s", "p")
        onNodeWithTag("check-update").performClick()
        shows("updateBanner")
        shot("u2-update-available")
        onNodeWithTag("installUpdate").performClick()
        shows("update-progress")
        shot("u3-update-downloading")
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
    /** The live helpers: the rail beside a chat, a helper's log, the chat's agent line and the Now page count. */
    @Test
    fun `render the helpers screens`() = runComposeUiTest {
        if (out == null) return@runComposeUiTest
        FakeClaudeHost().use { a ->
            a.hasChat = true
            a.hasSessions = true
            val s = Services.open(Files.createTempDirectory("dst-helper-shots").toFile())
            setContent { App(s) }
            pair(s, a)
            with(DeckTest) { go("chat-myproject") }
            onNodeWithTag("chat-myproject").performClick()
            shows("start-chat-dialog")
            onNodeWithTag("start-new").performClick()
            shows("chat-input")
            a.chat.eventTime = System.currentTimeMillis() / 1000.0 - 250
            onNodeWithTag("chat-input").performTextInput("start helpers for the tests and the CI logs")
            onNodeWithTag("chat-send").performClick()
            shows("helpers-rail")
            val chat = a.chat.ids().single()
            a.chat.helperStep(chat, "htests", "Bash: go test ./...")
            a.chat.helperSaid(chat, "htests", "Running the unit tests in pve-runners first.")
            a.chat.helperStep(chat, "hlogs", "Read: ci/logs/build.txt")
            pollUntil("the steps") { onNodeWithText("Bash: go test ./...", substring = true).assertExists(); true }
            onNodeWithText("▸ Ran 2 agents").performClick()
            Thread.sleep(500)
            shot("h1-chat-helpers-rail")
            onNodeWithTag("helper-htests").performClick()
            shows("helper-log")
            pollUntil("the log") { onNodeWithText("Running the unit tests in pve-runners first.").assertExists(); true }
            shot("h2-helper-log-live")
            a.chat.helperSaid(chat, "htests", "All 42 tests pass.")
            a.chat.helperEnd(chat, "htests", "completed", "All 42 tests pass.")
            shows("helper-log-summary")
            shot("h3-helper-log-done")
            onNodeWithTag("helper-log-close").performClick()
            Thread.sleep(500)
            shot("h4-chat-one-running")
            onNodeWithTag("back").performClick()
            shows("deck-menu")
            // Now lists the folder while Remote Control runs there, with its chats' helpers under its name.
            with(DeckTest) { go("start-myproject") }
            onNodeWithTag("start-myproject").performClick()
            pollUntil("the start") { a.actions.contains("myproject start") }
            with(DeckTest) { tab("now") }
            onNodeWithTag("claude-refresh").performClick()
            pollUntil("the count") { onNodeWithTag("running-helpers", useUnmergedTree = true).assertExists(); true }
            shot("h5-now-helpers-running")
        }
    }
}
