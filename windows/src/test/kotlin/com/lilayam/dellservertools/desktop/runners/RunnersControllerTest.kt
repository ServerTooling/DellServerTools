package com.lilayam.dellservertools.desktop.runners

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.desktop.ProxmoxController
import com.lilayam.dellservertools.desktop.storage.TrustStore
import com.lilayam.dellservertools.desktop.waitFor
import com.lilayam.dellservertools.testing.FakeProxmox
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** pve-runners through [RunnersController], against FakeProxmox's runners API over real pinned HTTPS. */
class RunnersControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var pve: FakeProxmox
    private lateinit var trust: TrustStore
    private val opened = CopyOnWriteArrayList<String>()

    @BeforeTest
    fun setUp() {
        pve = FakeProxmox()
        trust = TrustStore(File(Files.createTempDirectory("dst-runners").toFile(), "trust.json"))
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        pve.close()
    }

    private fun profile(tokenId: String = "") = ServerProfile(
        type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port,
        runnersPort = pve.port, apiTokenId = tokenId,
    )

    private fun controller() = RunnersController(scope, trust, openUrl = { opened += it; true }, restartWaitMs = 10)

    private fun connected(): RunnersController {
        val p = profile()
        trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
        val c = controller()
        c.connect(p, "s3cret")
        waitFor("settings") { c.state.value.settings != null && c.state.value.status != null }
        return c
    }

    @Test
    fun `asks to trust the Proxmox certificate first, then loads status, settings and actions`() {
        val p = profile()
        val c = controller()
        c.connect(p, "s3cret")
        waitFor("prompt") { c.state.value.certPrompt != null }
        assertEquals(PinnedTls.fingerprint(pve.certificate.certificate), c.state.value.certPrompt!!.fingerprint)
        c.trustCertificate(p, "s3cret")
        waitFor("settings") { c.state.value.settings != null }
        assertEquals("pve1", c.state.value.settings!!.hostId)
        assertTrue(c.state.value.actions.isNotEmpty())
        waitFor("status") { c.state.value.status != null }
        assertEquals("build-30", c.state.value.status!!.version)
    }

    @Test
    fun `an API token profile works without a login`() {
        val p = profile(tokenId = "root@pam!ci")
        trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
        val c = controller()
        c.connect(p, "token-secret")
        waitFor("settings") { c.state.value.settings != null }
        assertEquals(0, pve.logins.get())
    }

    @Test
    fun `a wrong password is a login failure`() {
        val p = profile()
        trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
        val c = controller()
        c.connect(p, "wrong")
        waitFor("error") { c.state.value.error != null }
        assertTrue(c.state.value.error!!.startsWith("Proxmox login failed"), c.state.value.error)
        assertNull(c.state.value.settings)
    }

    @Test
    fun `edits are tracked, undone, and saved as the whole form`() {
        val c = connected()
        c.edit("proxmox.max_runners", "6")
        c.edit("update.channel", "edge")  // unchanged: not an edit
        assertEquals(mapOf("proxmox.max_runners" to "6"), c.state.value.edits)
        c.discardEdits()
        assertTrue(c.state.value.edits.isEmpty())
        c.edit("proxmox.max_runners", "6")
        c.setNewPool("big")
        c.save()
        waitFor("saved") { pve.runners.lastSave != null }
        val saved = pve.runners.lastSave!!
        assertEquals("6", saved["proxmox.max_runners"])
        assertEquals("big", saved["new_pool"])
        assertEquals("true", saved["autoscale.enabled"])
        waitFor("reloaded") { !c.state.value.dirty && c.state.value.message == "Saved. pve-runners is restarting." }
    }

    @Test
    fun `a refused save shows the service's reason`() {
        val c = connected()
        c.edit("proxmox.max_runners", "many")
        c.save()
        waitFor("save error") { c.state.value.saveError != null }
        assertEquals("proxmox.max_runners must be a whole number, got \"many\"", c.state.value.saveError)
        assertNull(pve.runners.lastSave)
        assertTrue(c.state.value.dirty, "the edits stay to fix")
    }

    @Test
    fun `actions run with their arguments and adding an org opens GitHub in the browser`() {
        val c = connected()
        val withArg = c.state.value.actions.first { it.args.isNotEmpty() }
        c.runAction(withArg.name, mapOf("pool" to "default"))
        waitFor("started") { pve.runners.lastActionArgs == mapOf("pool" to "default") }
        waitFor("shown") { c.state.value.actions.first { it.name == withArg.name }.last != null }
        c.addTarget("my-org", org = true)
        waitFor("opened") { opened.isNotEmpty() && !c.state.value.addingTarget }
        assertEquals("org" to "my-org", pve.runners.lastTarget)
        assertEquals("Finish on GitHub, then refresh here.", c.state.value.message)
    }

    @Test
    fun `an expired ticket is renewed once`() {
        val c = connected()
        val logins = pve.logins.get()
        pve.runners.rejectTimes.set(1)
        c.reload()
        waitFor("relogin") { pve.logins.get() == logins + 1 }
        assertNull(c.state.value.error)
    }
}
