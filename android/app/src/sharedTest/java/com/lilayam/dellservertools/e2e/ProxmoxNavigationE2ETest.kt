package com.lilayam.dellservertools.e2e

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.testing.FakeProxmox
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProxmoxNavigationE2ETest : ProxmoxE2ETestBase() {

    @Test
    fun certificateIsRememberedAndTasksAndNodeScreensWork() {
        addServerAndConnect()
        waitForText("100 · web-01")

        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Tasks").performClick()
        waitForText("qmstart 100")
        compose.onNodeWithText("qmstart 100").performClick()
        waitForText("TASK OK")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()

        scrollListTo("pve") // the node sits below the guests
        waitForText("pve")
        compose.onNodeWithText("pve").performClick()
        waitForText("Node pve")
        waitForText("Xeon")
        // rpool mirrors the fake's SSD sda3 and HDD sdb3, and local is a folder on it.
        scrollListTo("local-zfs (zfspool)")
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("storage-media-local-zfs (zfspool)", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("storage-media-local-zfs (zfspool)", useUnmergedTree = true).assertTextEquals(" · SSD + HDD")
        scrollListTo("local (dir)")
        compose.onNodeWithTag("storage-media-local (dir)", useUnmergedTree = true).assertTextEquals(" · SSD + HDD")
        compose.onNodeWithContentDescription("Back").performClick()

        // Re-opening the server must not ask about the certificate again.
        compose.onNodeWithContentDescription("Back").performClick()
        waitForText("Lab PVE")
        launch()
        waitForText("Lab PVE")
        compose.onNodeWithText("Lab PVE").performClick()
        waitForText("100 · web-01")
        compose.onNodeWithText("Trust this server?").assertDoesNotExist()
    }
}
