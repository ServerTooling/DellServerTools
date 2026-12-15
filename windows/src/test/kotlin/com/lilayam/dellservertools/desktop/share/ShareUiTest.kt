package com.lilayam.dellservertools.desktop.share

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.node.pollUntil
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** Text handed to the app (Send to, the tray's clipboard item) opens Remember this and is saved on the paired PC. */
@OptIn(ExperimentalTestApi::class)
class ShareUiTest {
    private fun ComposeUiTest.shows(tag: String) = pollUntil("tag $tag to show") { onNodeWithTag(tag).assertIsDisplayed(); true }

    @Test
    fun `shared text without a paired PC says to pair one`() = runComposeUiTest {
        val s = Services.open(Files.createTempDirectory("dst-share-ui").toFile())
        setContent { App(s) }
        s.share.offer(SharedText("Buy oat milk"))
        shows("memory-share-nopc")
    }

    @Test
    fun `shared text is saved as a memory on the paired PC and the app says so`() = runComposeUiTest {
        FakeClaudeHost().use { agent ->
            agent.hasMemory = true
            val s = Services.open(Files.createTempDirectory("dst-share-ui").toFile())
            setContent { App(s) }
            onNodeWithTag("addLinuxPc").performClick()
            onNodeWithTag("field:name").performTextInput("Workstation")
            onNodeWithTag("field:host").performTextInput("127.0.0.1")
            onNodeWithTag("field:port").performTextReplacement(agent.port.toString())
            onNodeWithTag("field:pairCode").performTextInput("123456")
            onNodeWithTag("savePc").performClick()
            shows("deck-menu")

            s.share.offer(SharedText("The garage code changes on Fridays", "note.txt"))
            shows("memory-share-target")
            onNodeWithTag("memory-capture-text").assertTextContains("The garage code changes on Fridays")
            onNodeWithTag("memory-capture-save").performClick()
            shows("notice")
            onNodeWithTag("notice").assertTextContains("Saved to memory as", substring = true)
            assertEquals(1, agent.memory.entries.size)
            assertEquals("The garage code changes on Fridays", agent.memory.entries.values.single().body.trim())
        }
    }
}
