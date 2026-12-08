package com.lilayam.dellservertools.e2e

import android.graphics.Bitmap
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.io.File
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the Control Deck's pages, light and dark, with sample data into PNG files so the real screens can be looked
 * at without a device. Runs only when DECK_SHOTS_DIR names a folder:
 * `DECK_SHOTS_DIR=/tmp/shots ./gradlew testDebugUnitTest --tests '*DeckScreenshotTest*'`. The folder names are made up.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeckScreenshotTest : E2ETest() {
    private val dir: File? = System.getenv("DECK_SHOTS_DIR")?.takeIf { it.isNotBlank() }?.let { File(it).apply { mkdirs() } }
    private lateinit var agent: FakeClaudeHost

    @Before
    fun startAgent() {
        assumeTrue("DECK_SHOTS_DIR is not set", dir != null)
        agent = FakeClaudeHost()
    }

    @After
    fun stopAgent() {
        if (::agent.isInitialized) agent.close()
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        // The compose view drawn straight into a bitmap: captureToImage waits for a window copy Robolectric doesn't make.
        val view = compose.onNode(isRoot()).fetchSemanticsNode().root as android.view.View
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(image))
        File(dir, "android-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }


    private fun render(suffix: String, night: Boolean) {
        RuntimeEnvironment.setQualifiers("+w411dp-h891dp-" + (if (night) "night" else "notnight") + "-xxhdpi")
        agent.apply {
            hasFolderPrefs = true
            hasSessionState = true
            hasChat = true
            hasSessions = true
            hasMemory = true
            hasSearch = true
            hasUsage = true
            assistant.enabled = true
            val now = System.currentTimeMillis() / 1000
            for ((n, h) in listOf("api-server" to "ok", "web-client" to "ok", "docs-site" to "down", "build-tools" to "down")) {
                addFolder(n, lastUsed = now - 600, health = h)
            }
            addFolders(24)
            prefsConfigured = true
            shown.addAll(listOf("myproject", "waiting-one", "api-server", "web-client", "docs-site", "build-tools"))
            pinned.addAll(listOf("api-server", "docs-site"))
            startRemoteControl("myproject")
            liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission", "Bash: npm test", now - 300.0)
            liveSessions += FakeClaudeHost.Live("s2", "api-server", "Add pagination", "working")
        }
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
        waitForTag("needs-you-s1")
        // The pairing snackbar covers the bottom bar until it times out.
        waitUntil(30_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("Paired with", substring = true)).fetchSemanticsNodes().isEmpty() }
        shot("now-$suffix")
        deckTab("folders")
        waitForTag("folder-api-server")
        shot("folders-mine-$suffix")
        deckGo("folders-tab-hidden")
        compose.onNodeWithTag("folders-tab-hidden").performClick()
        waitForTag("folder-proj-001")
        shot("folders-hidden-$suffix")
        compose.onNodeWithTag("folders-tab-mine").performClick()
        openDeckFolder("myproject")
        shot("folder-open-$suffix")
        deckTab("system")
        waitForTag("host-health")
        shot("system-$suffix")
    }

    @Test
    fun light() = render("light", night = false)

    @Test
    fun dark() = render("dark", night = true)
}
