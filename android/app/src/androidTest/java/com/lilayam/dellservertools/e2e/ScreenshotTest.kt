package com.lilayam.dellservertools.e2e

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.io.File
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Takes PNGs of the main screens against the in-repo fakes, to look at a UI change before installing it.
 * Device only (Robolectric can't render), and only `scripts/emulator-screenshots.sh` keeps the files: it runs this
 * once per theme (`-e theme light|dark`, after switching the emulator's night mode) and copies
 * `files/screenshots` out of the app.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotTest : ProxmoxE2ETestBase() {
    private lateinit var agent: FakeClaudeHost
    private val theme = InstrumentationRegistry.getArguments().getString("theme") ?: "light"

    @Before
    fun startAgent() {
        agent = FakeClaudeHost()
    }

    @After
    fun stopAgent() = agent.close()

    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(600) // let ripples and the snackbar settle
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.filesDir, "screenshots").apply { mkdirs() }
        File(dir, "$theme-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun back() = compose.onNodeWithContentDescription("Back").performClick()

    @Test
    fun mainScreens() {
        addServerAndConnect()
        waitForText("100 · web-01")
        shot("2-proxmox")

        scrollListTo("GitHub runners (pve-runners)")
        tap("open-runners")
        waitForText("1 / 4 runners")
        shot("3-runners")
        back()
        waitForText("100 · web-01")
        back()

        waitForText("Linux PC (Claude)")
        tap("add-linux-claude")
        waitForText("Pairing code")
        type("field-name", "mypc")
        type("field-host", "127.0.0.1")
        type("field-port", agent.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        waitForText("Linux · Claude · 127.0.0.1:${agent.port}")
        waitUntil { compose.onAllNodesWithText("Online").fetchSemanticsNodes().size >= 2 }
        // The "Paired with…" snackbar would cover the bottom of this shot and the next.
        waitUntil(15_000) { compose.onAllNodesWithText("Paired with", substring = true).fetchSemanticsNodes().isEmpty() }
        shot("1-home")

        compose.onAllNodesWithText("mypc").onLast().performClick()
        waitForText("Agent 1.0.0 · API v1")
        waitUntil { compose.onAllNodes(hasTestTag("host-health")).fetchSemanticsNodes().isNotEmpty() }
        shot("4-claude")
        compose.onNodeWithTag("claude-folders").performScrollToNode(hasTestTag("folder-myproject"))
        shot("5-claude-folders")
        back()

        compose.onNodeWithText("Lab PVE").performClick()
        waitForText("100 · web-01")
        compose.onNodeWithText("100 · web-01").performClick()
        // The guest screen repeats the overview's title; wait for the overview's stat strip to go instead.
        waitUntil { compose.onAllNodes(hasTestTag("pve-stats")).fetchSemanticsNodes().isEmpty() }
        Thread.sleep(2_000) // its status and config load
        shot("6-guest")
    }
}
