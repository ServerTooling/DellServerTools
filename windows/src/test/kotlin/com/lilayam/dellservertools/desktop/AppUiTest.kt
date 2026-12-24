package com.lilayam.dellservertools.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.testing.FakeIdracWeb
import com.lilayam.dellservertools.testing.FakeProxmox
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The main flows, driven through test tags against the in-repo fakes. */
@OptIn(ExperimentalTestApi::class)
class AppUiTest {
    private fun services() = Services.open(Files.createTempDirectory("dst-ui").toFile())

    @Test
    fun `add, edit and delete a server profile`() = runComposeUiTest {
        val s = services()
        setContent { App(s) }
        onNodeWithTag("emptyHint").assertIsDisplayed()

        onNodeWithTag("addServer").performClick()
        onNodeWithTag("field:name").performTextInput("R710")
        onNodeWithTag("field:host").performTextInput("192.0.2.10")
        onNodeWithTag("field:secret").performTextInput("calvin")
        onNodeWithTag("rememberPassword").performClick()
        onNodeWithTag("saveServer").performClick()
        onNodeWithTag("server:R710").assertIsDisplayed()
        val saved = s.profiles.value.single()
        assertEquals(ServerType.IDRAC6, saved.type)
        assertEquals(22, saved.port)
        assertEquals("calvin", s.storedSecret(saved))

        onNodeWithTag("edit:R710").performClick()
        onNodeWithTag("field:name").performTextReplacement("R710-2")
        onNodeWithTag("saveServer").performClick()
        assertEquals("R710-2", s.profiles.value.single().name)
        assertEquals("calvin", s.storedSecret(saved), "blank password keeps the stored one")

        onNodeWithTag("delete:R710-2").performClick()
        onNodeWithTag("emptyHint").assertIsDisplayed()
        assertNull(s.storedSecret(saved))
    }

    @Test
    fun `hide a server and show it again, keeping its saved password`() = runComposeUiTest {
        val s = services()
        setContent { App(s) }
        onNodeWithTag("addServer").performClick()
        onNodeWithTag("field:name").performTextInput("R710")
        onNodeWithTag("field:host").performTextInput("192.0.2.10")
        onNodeWithTag("field:secret").performTextInput("calvin")
        onNodeWithTag("rememberPassword").performClick()
        onNodeWithTag("saveServer").performClick()
        val saved = s.profiles.value.single()

        onNodeWithTag("hide:R710").performClick()
        onNodeWithTag("server:R710").assertDoesNotExist()
        onNodeWithTag("hiddenToggle").assertTextContains("Show hidden servers (1)")
        assertTrue(s.profiles.value.single().hidden)
        assertEquals("calvin", s.storedSecret(saved), "hiding keeps the stored password")

        onNodeWithTag("hiddenToggle").performClick()
        onNodeWithTag("show:R710").performClick()
        onNodeWithTag("server:R710").assertIsDisplayed()
        onNodeWithTag("hiddenToggle").assertDoesNotExist()
        assertEquals(false, s.profiles.value.single().hidden)
    }

    @Test
    fun `adding a Proxmox server defaults the API port and offers realm and token fields`() = runComposeUiTest {
        val s = services()
        setContent { App(s) }
        onNodeWithTag("addServer").performClick()
        onNodeWithTag("type:PROXMOX").performClick()
        onNodeWithTag("field:realm").assertIsDisplayed()
        onNodeWithTag("field:host").performTextInput("192.0.2.11")
        onNodeWithTag("saveServer").performClick()
        assertEquals(8006, s.profiles.value.single().port)
    }

    @Test
    fun `iDRAC terminal screen shows quick commands and asks before power actions`() = runComposeUiTest {
        val ssh = FakeSsh(legacyOnly = true)
        try {
            val s = services()
            val p = ServerProfile(type = ServerType.IDRAC6, name = "idrac", host = "127.0.0.1", username = "root", port = ssh.port, rememberPassword = true)
            s.save(p, "calvin")
            setContent { App(s) }
            onNodeWithTag("open:idrac").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("trustOk").assertIsDisplayed() }.isSuccess }
            onNodeWithTag("trustOk").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("terminalText").assertIsDisplayed() }.isSuccess && ssh.commands.isEmpty() }
            waitUntil(timeoutMillis = 10_000) { s.trust.fingerprintFor("ssh:127.0.0.1:${ssh.port}") != null }

            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("quick:Power status").assertIsEnabled() }.isSuccess }
            onNodeWithTag("quick:Power status").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { ssh.commands.isNotEmpty() }
            assertEquals("racadm serveraction powerstatus", ssh.commands.first())

            onNodeWithTag("quick:Power off").performScrollTo().performClick()
            onNodeWithTag("confirmText").assertIsDisplayed()
            onNodeWithTag("confirmNo").performClick()
            assertEquals(1, ssh.commands.size, "cancelled power action sends nothing")
            onNodeWithTag("quick:Power off").performScrollTo().performClick()
            onNodeWithTag("confirmYes").performClick()
            waitUntil(timeoutMillis = 10_000) { ssh.commands.contains("racadm serveraction powerdown") }
        } finally {
            ssh.close()
        }
    }

    @Test
    fun `iDRAC screen preview trusts the certificate and shows the image`() = runComposeUiTest {
        val web = FakeIdracWeb()
        try {
            val s = services()
            val p = ServerProfile(type = ServerType.IDRAC6, name = "idrac", host = "127.0.0.1", username = "root", webPort = web.port, rememberPassword = true)
            s.save(p, "calvin")
            setContent { App(s) }
            onNodeWithTag("preview:idrac").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("trustOk").assertIsDisplayed() }.isSuccess }
            onNodeWithTag("fingerprintText").assertIsDisplayed()
            onNodeWithTag("trustOk").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("previewImage").assertIsDisplayed() }.isSuccess }
            assertTrue(web.captures.get() >= 1)
        } finally {
            web.close()
        }
    }

    @Test
    fun `iDRAC screen preview refreshes itself while Auto is on and stops when it is off`() = runComposeUiTest {
        val web = FakeIdracWeb()
        try {
            val s = services()
            val p = ServerProfile(type = ServerType.IDRAC6, name = "idrac", host = "127.0.0.1", username = "root", webPort = web.port, rememberPassword = true)
            s.save(p, "calvin")
            s.trust.save(IdracPreviewController.tlsId(p), PinnedTls.fingerprint(web.certificate.certificate))
            setContent { App(s) }
            onNodeWithTag("preview:idrac").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("previewImage").assertIsDisplayed() }.isSuccess }
            waitUntil(timeoutMillis = 20_000) { web.captures.get() >= 3 }

            onNodeWithTag("autoRefresh").performClick()
            waitForIdle()
            Thread.sleep(500) // a refresh already started may still land
            val count = web.captures.get()
            Thread.sleep(PREVIEW_AUTO_REFRESH_MS + 1_000)
            assertEquals(count, web.captures.get(), "no refresh with Auto off")
        } finally {
            web.close()
        }
    }

    @Test
    fun `Proxmox screen lists guests and power buttons call the API`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            val s = services()
            val p = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port, rememberPassword = true)
            s.save(p, "s3cret")
            s.trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
            setContent { App(s) }
            onNodeWithTag("open:pve").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("guest:100").assertIsDisplayed() }.isSuccess }
            onNodeWithTag("node:pve").assertIsDisplayed()
            onNodeWithTag("guest:200").assertIsDisplayed()
            onNodeWithTag("shutdown:200").performClick()
            waitUntil(timeoutMillis = 10_000) { pve.lastCall("POST", "/nodes/pve/lxc/200/status/shutdown") != null }
        } finally {
            pve.close()
        }
    }

    @Test
    fun `Proxmox screen opens a guest's details and its New VM form, and returns`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            val s = services()
            val p = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port, rememberPassword = true)
            s.save(p, "s3cret")
            s.trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
            setContent { App(s) }
            onNodeWithTag("open:pve").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("details:100").assertIsDisplayed() }.isSuccess }
            onNodeWithTag("details:100").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("guest-action-start").assertIsDisplayed() }.isSuccess }
            onNodeWithTag("back").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("newVm").assertIsDisplayed() }.isSuccess }
            onNodeWithTag("newVm").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("vm-submit").assertExists() }.isSuccess }
        } finally {
            pve.close()
        }
    }

    @Test
    fun `a server without a remembered password asks for it first`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            val s = services()
            val p = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port)
            s.save(p, null)
            s.trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
            setContent { App(s) }
            onNodeWithTag("open:pve").performClick()
            onNodeWithTag("gatePassword").performTextInput("s3cret")
            onNodeWithTag("gateOk").performClick()
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("guest:100").assertIsDisplayed() }.isSuccess }
        } finally {
            pve.close()
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.untilTag(tag: String) =
        waitUntil(timeoutMillis = 20_000) { runCatching { onNodeWithTag(tag).assertExists() }.isSuccess }

    private fun androidx.compose.ui.test.ComposeUiTest.openProxmox(pve: FakeProxmox) {
        val s = services()
        val p = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port, rememberPassword = true)
        s.save(p, "s3cret")
        s.trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
        setContent { App(s) }
        onNodeWithTag("open:pve").performClick()
    }

    @Test
    fun `guest detail opens Firewall and Graphs over itself and Back returns to the same guest`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            openProxmox(pve)
            untilTag("details:200")
            // One entry point per guest: the card has Details, the tools live in the detail.
            onNodeWithTag("graphs:200").assertDoesNotExist()
            onNodeWithTag("firewall:200").assertDoesNotExist()
            onNodeWithTag("details:200").performClick()
            untilTag("guest-firewall")
            onNodeWithTag("guest-firewall").performClick()
            untilTag("tool-back")
            onNodeWithTag("tool-back").performClick()
            untilTag("guest-graphs")
            onNodeWithTag("guest-graphs").performClick()
            untilTag("graph-refresh")
            onNodeWithTag("tool-back").performClick()
            untilTag("guest-graphs")
            // Leaving the detail returns to the list.
            onNodeWithTag("back").performClick()
            untilTag("details:200")
        } finally {
            pve.close()
        }
    }

    @Test
    fun `guest detail Shell and Unlock open the SSH terminal`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            openProxmox(pve)
            untilTag("details:200")
            onNodeWithTag("details:200").performClick()
            untilTag("guest-shell")
            waitUntil(timeoutMillis = 20_000) { runCatching { onNodeWithTag("guest-shell").assertIsEnabled() }.isSuccess }
            onNodeWithTag("guest-shell").performClick()
            // The terminal screen (its status line) replaces the Proxmox screens; Back leaves it for the profiles.
            untilTag("status")
        } finally {
            pve.close()
        }
    }

    @Test
    fun `a storage's Restore leads to the restore screen with that backup`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            openProxmox(pve)
            untilTag("open-storage:local")
            onNodeWithTag("open-storage:local").performClick()
            val backup = "volume-vzdump-qemu-100-2026_10_13-01_00_00.vma.zst"
            untilTag(backup)
            onNode(androidx.compose.ui.test.hasScrollAction()).performScrollToNode(androidx.compose.ui.test.hasTestTag(backup))
            onNodeWithTag(backup).performClick()
            untilTag("volume-restore")
            onNodeWithTag("volume-restore").performClick()
            // Preselected volid: straight to the restore form.
            untilTag("restore-vmid")
        } finally {
            pve.close()
        }
    }

    @Test
    fun `Add storage is reachable from the Proxmox screen`() = runComposeUiTest {
        val pve = FakeProxmox()
        try {
            openProxmox(pve)
            untilTag("node-add-storage")
            onNodeWithTag("node-add-storage").performClick()
            untilTag("tool-back")
        } finally {
            pve.close()
        }
    }
}

@OptIn(ExperimentalTestApi::class)
class UpdateUiTest {
    private val release = com.lilayam.dellservertools.desktop.update.WindowsRelease(listOf(0, 2, 0), "windows-v0.2.0", "m", "s", "p")

    @Test
    fun `an available update is offered, downloaded, installed and the app exits`() = runComposeUiTest {
        val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
        var downloaded: java.io.File? = null
        var launched: java.io.File? = null
        var exited = false
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val controller = com.lilayam.dellservertools.desktop.update.UpdateController(
            scope, installed = "0.1.0", check = { release },
            download = { _, f, _ -> downloaded = f }, launch = { launched = it }, downloadDir = Files.createTempDirectory("dst-dl").toFile(),
            linux = false,
        )
        setContent { App(s, controller) { exited = true } }
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("updateBanner").assertIsDisplayed() }.isSuccess }
        onNodeWithTag("installUpdate").performClick()
        waitUntil(timeoutMillis = 10_000) { exited }
        assertEquals(downloaded, launched)
        assertTrue(launched!!.name.endsWith("0.2.0.msi"))
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun `an automatic check that fails stays quiet, a manual one shows why`() = runComposeUiTest {
        val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        var checks = 0
        val controller = com.lilayam.dellservertools.desktop.update.UpdateController(scope, installed = "0.1.0",
            check = { checks++; error("offline") }, downloadDir = Files.createTempDirectory("dst-dl").toFile())
        setContent { App(s, controller) }
        waitUntil(timeoutMillis = 10_000) { checks == 1 && !controller.state.value.checking }
        onNodeWithTag("updateError").assertDoesNotExist()
        onNodeWithTag("app-version").assertTextContains("0.1.0", substring = true)
        onNodeWithTag("check-update").performClick()
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("updateError").assertIsDisplayed() }.isSuccess }
        onNodeWithTag("updateBanner").assertDoesNotExist()
        onNodeWithTag("update-message-ok").performClick()
        onNodeWithTag("updateError").assertDoesNotExist()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun `check for updates says when the app is up to date, and Later hides an update`() = runComposeUiTest {
        val s = Services.open(Files.createTempDirectory("dst-ui").toFile())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        var next: com.lilayam.dellservertools.desktop.update.WindowsRelease? = null
        val controller = com.lilayam.dellservertools.desktop.update.UpdateController(scope, installed = "0.1.0",
            check = { next }, downloadDir = Files.createTempDirectory("dst-dl").toFile())
        setContent { App(s, controller) }
        onNodeWithTag("check-update").performClick()
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("update-message").assertIsDisplayed() }.isSuccess }
        onNodeWithTag("update-message").assertTextEquals(com.lilayam.dellservertools.desktop.update.UpdateController.UP_TO_DATE)
        next = release
        onNodeWithTag("check-update").performClick()
        waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithTag("updateBanner").assertIsDisplayed() }.isSuccess }
        onNodeWithTag("update-message").assertDoesNotExist()
        onNodeWithTag("update-later").performClick()
        onNodeWithTag("updateBanner").assertDoesNotExist()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}
