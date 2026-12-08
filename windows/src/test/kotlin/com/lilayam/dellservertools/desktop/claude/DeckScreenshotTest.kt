package com.lilayam.dellservertools.desktop.claude

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.DeckTest.openFolder
import com.lilayam.dellservertools.desktop.claude.DeckTest.tab
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * Renders the Control Deck's pages with sample data into PNG files, for looking at the real screens without a device.
 * Runs only when DECK_SHOTS_DIR names a folder (`DECK_SHOTS_DIR=/tmp/shots ./gradlew test --tests '*DeckScreenshotTest*'`);
 * otherwise it does nothing. The folder names are made up.
 */
@OptIn(ExperimentalTestApi::class)
class DeckScreenshotTest {
    private val out: File? = System.getenv("DECK_SHOTS_DIR")?.takeIf { it.isNotBlank() }?.let { File(it).apply { mkdirs() } }

    private fun ComposeUiTest.shot(name: String) {
        waitForIdle()
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(out, "windows-$name.png"))
    }

    @Test
    fun `render the deck pages`() = runComposeUiTest {
        if (out == null) return@runComposeUiTest
        FakeClaudeHost().use { a ->
            a.hasFolderPrefs = true
            a.hasSessionState = true
            a.hasChat = true
            a.hasSessions = true
            a.hasMemory = true
            a.hasSearch = true
            a.hasUsage = true
            a.assistant.enabled = true
            val now = System.currentTimeMillis() / 1000
            for ((n, h) in listOf("api-server" to "ok", "web-client" to "ok", "docs-site" to "down", "build-tools" to "down")) {
                a.addFolder(n, lastUsed = now - 600, health = h)
            }
            a.addFolders(24)
            a.prefsConfigured = true
            a.shown.addAll(listOf("myproject", "waiting-one", "api-server", "web-client", "docs-site", "build-tools"))
            a.pinned.addAll(listOf("api-server", "docs-site"))
            a.startRemoteControl("myproject")
            a.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission",
                "Bash: npm test", now - 300.0)
            a.liveSessions += FakeClaudeHost.Live("s2", "api-server", "Add pagination", "working")
            a.apiKeyPresent = false
            val s = Services.open(Files.createTempDirectory("dst-shots").toFile())
            setContent { App(s) }
            onNodeWithTag("addLinuxPc").performClick()
            onNodeWithTag("field:name").performTextInput("Workstation")
            onNodeWithTag("field:host").performTextInput("127.0.0.1")
            onNodeWithTag("field:port").performTextReplacement(a.port.toString())
            onNodeWithTag("field:pairCode").performTextInput("123456")
            onNodeWithTag("savePc").performClick()
            pollUntil("the deck") { onNodeWithTag("needs-you-s1").assertIsDisplayed(); true }
            pollUntil("favourites") { onNodeWithTag("fav-api-server").assertIsDisplayed(); true }
            Thread.sleep(500)
            shot("now")
            tab("folders")
            pollUntil("folders") { onNodeWithTag("folder-api-server").assertIsDisplayed(); true }
            shot("folders-mine")
            onNodeWithTag("folders-tab-hidden").performClick()
            pollUntil("hidden") { onNodeWithTag("show-proj-001").assertIsDisplayed(); true }
            shot("folders-hidden")
            onNodeWithTag("folders-tab-mine").performClick()
            openFolder("myproject")
            shot("folder-open")
            tab("system")
            pollUntil("system") { onNodeWithTag("host-health").assertIsDisplayed(); true }
            shot("system")
        }
    }
}
