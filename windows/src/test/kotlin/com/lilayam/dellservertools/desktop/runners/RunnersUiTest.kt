package com.lilayam.dellservertools.desktop.runners

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.desktop.App
import com.lilayam.dellservertools.desktop.ProxmoxController
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.testing.FakeProxmox
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Runners screen, reached from the Proxmox screen, against FakeProxmox's pve-runners API. */
@OptIn(ExperimentalTestApi::class)
class RunnersUiTest {
    private fun ComposeUiTest.shows(tag: String) =
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag(tag).assertIsDisplayed() }.isSuccess }

    @Test
    fun `open Runners from Proxmox, see the overview, run an action after confirming, and save a setting`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
            val p = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port,
                runnersPort = pve.port, rememberPassword = true)
            s.save(p, "s3cret")
            s.trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
            setContent { App(s) }
            onNodeWithTag("open:pve").performClick()
            onNodeWithTag("openRunners").performClick()
            shows("runners-count")
            shows("runner-run-9000")
            shows("runner-usage-9000")

            onNodeWithTag("runners-tab-Actions").performClick()
            val action = "spawn"
            waitUntil(timeoutMillis = 10_000) {
                runCatching { onNodeWithTag("runners-actions").performScrollToNode(hasTestTag("run-$action")) }.isSuccess
            }
            onNodeWithTag("arg-$action-pool").performTextReplacement("default")
            onNodeWithTag("run-$action").performClick()
            shows("confirm-run")
            onNodeWithTag("confirm-run").performClick()
            waitUntil(timeoutMillis = 10_000) { pve.runners.lastActionArgs == mapOf("pool" to "default") }

            onNodeWithTag("runners-tab-Settings").performClick()
            shows("runners-settings")
            onNodeWithTag("runners-settings").performScrollToNode(hasTestTag("field-new_pool"))
            onNodeWithTag("field-new_pool").performTextReplacement("big")
            onNodeWithTag("runners-save").performClick()
            waitUntil(timeoutMillis = 10_000) { pve.runners.lastSave != null }
            assertEquals("big", pve.runners.lastSave!!["new_pool"])

            onNodeWithTag("back").performClick()
            shows("openRunners")
        } finally {
            pve.close()
        }
    }

    @Test
    fun `the Proxmox form keeps the pve-runners port`() = runComposeUiTest {
        val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
        setContent { App(s) }
        onNodeWithTag("addServer").performClick()
        onNodeWithTag("type:PROXMOX").performClick()
        onNodeWithTag("field:host").performTextReplacement("192.0.2.11")
        onNodeWithTag("field:runnersPort").performTextReplacement("9000")
        onNodeWithTag("saveServer").performClick()
        assertEquals(9000, s.profiles.value.single().runnersPort)
    }
}
