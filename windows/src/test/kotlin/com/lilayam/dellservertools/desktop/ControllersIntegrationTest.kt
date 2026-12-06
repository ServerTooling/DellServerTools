package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.core.IdracCommands
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.desktop.storage.TrustStore
import com.lilayam.dellservertools.testing.FakeIdracWeb
import com.lilayam.dellservertools.testing.FakeProxmox
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The desktop controllers against the in-repo fakes over real sockets (never a live server). */
class ControllersIntegrationTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closeables = mutableListOf<AutoCloseable>()
    private val trust = TrustStore(File(Files.createTempDirectory("dst-trust").toFile(), "trust.json"))

    @AfterEach
    fun tearDown() {
        scope.cancel()
        closeables.forEach { it.close() }
    }

    private fun <T : AutoCloseable> T.tracked(): T = also { closeables += it }

    private fun idracProfile(port: Int, webPort: Int = 443) =
        ServerProfile(type = ServerType.IDRAC6, name = "idrac", host = "127.0.0.1", username = "root", port = port, webPort = webPort)

    // ---- SSH terminal ----

    @Test
    fun `iDRAC terminal connects with legacy algorithms, trusts the host key once, and runs a power quick command`() {
        val ssh = FakeSsh(legacyOnly = true).tracked()
        val keys = MemoryHostKeys()
        val t = TerminalController(scope, keys)
        val p = idracProfile(ssh.port)

        t.connect(p, "calvin")
        waitFor("host key prompt") { t.state.value.hostKeyPrompt != null }
        assertTrue(t.state.value.hostKeyPrompt!!.fingerprint.startsWith("SHA256:"))
        assertNull(keys.fingerprintFor("ssh:127.0.0.1:${ssh.port}"))

        t.acceptHostKey()
        waitFor("connected and at the iDRAC prompt") {
            t.state.value.status == ConnectionStatus.CONNECTED && IdracCommands.isAtIdracPrompt(t.state.value.lines)
        }
        assertNotNull(keys.fingerprintFor("ssh:127.0.0.1:${ssh.port}"))

        val cycle = IdracCommands.quickCommands.first { it.label == "Power cycle" }
        assertTrue(cycle.needsConfirmation)
        t.sendLine(cycle.command)
        waitFor("power cycle reply") { t.state.value.lines.any { it.contains("Server power operation initiated") } }
        assertEquals(listOf("racadm serveraction powercycle"), ssh.commands)
        t.disconnect()
        assertEquals(ConnectionStatus.DISCONNECTED, t.state.value.status)
    }

    @Test
    fun `legacy algorithms are scoped to iDRAC profiles, a Proxmox host profile cannot use them`() {
        val ssh = FakeSsh(legacyOnly = true).tracked()
        val t = TerminalController(scope, MemoryHostKeys())
        val host = ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root@pam", sshPort = ssh.port)
        t.connect(host, "calvin")
        waitFor("failure") { t.state.value.error != null }
        assertTrue(t.state.value.error!!.contains("negotiation", ignoreCase = true), t.state.value.error)
    }

    @Test
    fun `wrong password is reported as a login failure`() {
        val ssh = FakeSsh(legacyOnly = true).tracked()
        val keys = MemoryHostKeys()
        val t = TerminalController(scope, keys)
        t.connect(idracProfile(ssh.port), "nope")
        waitFor("host key prompt") { t.state.value.hostKeyPrompt != null }
        t.acceptHostKey()
        waitFor("auth error") { t.state.value.error != null }
        assertTrue(t.state.value.error!!.startsWith("Login failed"), t.state.value.error)
    }

    // ---- iDRAC preview ----

    @Test
    fun `iDRAC preview asks to trust the certificate, pins it, then shows the screen and logs out`() {
        val web = FakeIdracWeb().tracked { it.close() }
        val c = IdracPreviewController(scope, trust)
        val p = idracProfile(22, web.port)

        c.refresh(p, "calvin")
        waitFor("cert prompt") { c.state.value.certPrompt != null }
        assertEquals(PinnedTls.fingerprint(web.certificate.certificate), c.state.value.certPrompt!!.fingerprint)

        c.trustCertificate(p, "calvin")
        waitFor("image") { c.state.value.image != null }
        assertTrue(FakeIdracWeb.SCREEN_PNG.contentEquals(c.state.value.image))
        waitFor("logout") { web.logouts.get() >= 1 }
    }

    @Test
    fun `iDRAC preview reports a bad password`() {
        val web = FakeIdracWeb().tracked { it.close() }
        trust.save(IdracPreviewController.tlsId(idracProfile(22, web.port)), PinnedTls.fingerprint(web.certificate.certificate))
        val c = IdracPreviewController(scope, trust)
        c.refresh(idracProfile(22, web.port), "wrong")
        waitFor("error") { c.state.value.error != null }
        assertNull(c.state.value.image)
    }

    // ---- Proxmox ----

    private fun pveProfile(pve: FakeProxmox) =
        ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port)

    @Test
    fun `Proxmox login, node and guest list, and start-stop-shutdown-reboot send the right API calls`() {
        val pve = FakeProxmox().tracked { it.close() }
        val p = pveProfile(pve)
        trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
        val c = ProxmoxController(scope, trust)
        c.connect(p, "s3cret")
        waitFor("resources") { c.state.value.guests.isNotEmpty() }
        assertNotNull(c.state.value.version)
        assertEquals(listOf("pve"), c.state.value.nodes.map { it.name })
        assertEquals(listOf(100, 200), c.state.value.guests.map { it.vmid })

        val vm = c.state.value.guests.first { it.vmid == 100 }
        val ct = c.state.value.guests.first { it.vmid == 200 }
        for (action in listOf("start", "shutdown", "reboot", "stop")) {
            c.guestAction(vm, action)
            waitFor("$action call") { pve.lastCall("POST", "/nodes/pve/qemu/100/status/$action") != null }
        }
        c.guestAction(ct, "shutdown")
        waitFor("ct shutdown") { pve.lastCall("POST", "/nodes/pve/lxc/200/status/shutdown") != null }
    }

    @Test
    fun `Proxmox self-signed certificate must be approved first`() {
        val pve = FakeProxmox().tracked { it.close() }
        val p = pveProfile(pve)
        val c = ProxmoxController(scope, trust)
        c.connect(p, "s3cret")
        waitFor("cert prompt") { c.state.value.certPrompt != null }
        assertEquals(0, pve.logins.get())
        c.trustCertificate(p, "s3cret")
        waitFor("resources") { c.state.value.resources.isNotEmpty() }
        assertEquals(PinnedTls.fingerprint(pve.certificate.certificate), trust.fingerprintFor(ProxmoxController.tlsId(p)))
    }

    @Test
    fun `Proxmox wrong password shows an error`() {
        val pve = FakeProxmox().tracked { it.close() }
        val p = pveProfile(pve)
        trust.save(ProxmoxController.tlsId(p), PinnedTls.fingerprint(pve.certificate.certificate))
        val c = ProxmoxController(scope, trust)
        c.connect(p, "bad")
        waitFor("error") { c.state.value.error != null }
        assertTrue(c.state.value.resources.isEmpty())
    }

    private fun <T> T.tracked(close: (T) -> Unit): T = also { closeables += AutoCloseable { close(it) } }
}
