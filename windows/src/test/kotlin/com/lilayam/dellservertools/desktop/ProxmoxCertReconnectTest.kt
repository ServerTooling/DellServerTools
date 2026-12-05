package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.desktop.storage.TrustStore
import com.lilayam.dellservertools.testing.FakeProxmox
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** After the app changes the node's certificate, the controller trusts exactly that one without asking. */
class ProxmoxCertReconnectTest {
    private fun profile(pve: FakeProxmox) =
        ServerProfile(type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port)

    @Test
    fun `an expected certificate is trusted on reconnect, an unexpected one prompts`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pve = FakeProxmox()
        try {
            val trust = TrustStore(File(Files.createTempDirectory("dst-trust").toFile(), "trust.json"))
            val p = profile(pve)
            val real = PinnedTls.fingerprint(pve.certificate.certificate)
            trust.save(ProxmoxController.tlsId(p), real)
            val c = ProxmoxController(scope, trust)
            c.connect(p, "s3cret")
            waitFor("connected") { c.state.value.resources.isNotEmpty() }

            // The pinned certificate no longer matches (the node now serves another one), but we expected the real one.
            trust.save(ProxmoxController.tlsId(p), "AA:BB")
            c.reconnectWithCertificate(real.lowercase(), waitMs = 0)
            waitFor("trusted again") { trust.fingerprintFor(ProxmoxController.tlsId(p)) == real }
            waitFor("reconnected") { c.state.value.error == null && c.state.value.certPrompt == null && !c.state.value.loading }
            assertNull(c.state.value.certPrompt)

            // Nothing expected now: a mismatch asks the user.
            trust.save(ProxmoxController.tlsId(p), "AA:BB")
            c.reconnectWithCertificate(null, waitMs = 0)
            waitFor("prompt") { c.state.value.certPrompt != null }
            assertEquals(real, c.state.value.certPrompt!!.fingerprint)
        } finally {
            scope.cancel()
            pve.close()
        }
    }
}
