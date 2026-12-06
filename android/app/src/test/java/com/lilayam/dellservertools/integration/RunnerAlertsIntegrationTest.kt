package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.core.proxmox.RunnerAlertMemory
import com.lilayam.dellservertools.core.proxmox.RunnerAlerts
import com.lilayam.dellservertools.core.proxmox.RunnerCheck
import com.lilayam.dellservertools.core.proxmox.RunnerFailures
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.testing.FakeProxmox
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** [RunnerFailures.check] against the fake pve-runners API: what is a failure, and what is only a bad network. */
class RunnerAlertsIntegrationTest {
    private lateinit var pve: FakeProxmox
    private lateinit var fingerprint: String

    @BeforeEach
    fun setUp() {
        pve = FakeProxmox()
        fingerprint = PinnedTls.fingerprint(pve.certificate.certificate)
        pve.runners.statusWarnings = emptyList()
    }

    @AfterEach
    fun tearDown() = pve.close()

    private fun client(pin: String? = fingerprint, port: Int = pve.port) =
        RunnersClient(ProxmoxClient("127.0.0.1", port, ProxmoxCredentials.Password("root@pam", "s3cret"), pin), "127.0.0.1", port)

    @Test
    fun `a healthy host has no failures`() {
        assertEquals(RunnerCheck.Found(emptyList()), RunnerFailures.check(client()))
    }

    @Test
    fun `a failed runner service is a failure that alerts once while it lasts, and again after it cleared`() {
        pve.runners.statusPending = listOf("9000 (runner service failed)", "9001 (ephemeral runner finished)")
        val found = RunnerFailures.check(client()) as RunnerCheck.Found
        assertEquals(listOf("runner:9000"), found.failures.map { it.key })
        assertTrue(found.failures.single().text.contains("gh-pve1-default-9000"))

        val first = RunnerAlerts.decide(RunnerAlertMemory(), found)
        assertEquals(1, first.notify.size)
        val again = RunnerAlerts.decide(first.memory, RunnerFailures.check(client()))
        assertEquals(0, again.notify.size)

        pve.runners.statusPending = emptyList()
        val cleared = RunnerAlerts.decide(again.memory, RunnerFailures.check(client()))
        pve.runners.statusPending = listOf("9000 (runner service failed)")
        assertEquals(1, RunnerAlerts.decide(cleared.memory, RunnerFailures.check(client())).notify.size)
    }

    @Test
    fun `a service warning and a failing service are failures`() {
        pve.runners.statusWarnings = listOf("the datacenter firewall is off")
        val warn = RunnerFailures.check(client()) as RunnerCheck.Found
        assertEquals("Runners need attention", warn.failures.single().title)

        pve.runners.statusWarnings = emptyList()
        pve.runners.statusFailure = 502
        val down = RunnerFailures.check(client()) as RunnerCheck.Found
        assertEquals(listOf("service:502"), down.failures.map { it.key })
    }

    @Test
    fun `an unreachable host, a changed certificate or a refused login is not a runner failure`() {
        // Nothing listens here.
        assertEquals(RunnerCheck.Inconclusive, RunnerFailures.check(client(port = 1)))
        // A pin that doesn't match the host's certificate.
        assertEquals(RunnerCheck.Inconclusive, RunnerFailures.check(client(pin = "00".repeat(32))))
        // The service refuses the credentials (401), which a settings change fixes, not a runner failure.
        pve.runners.rejectTimes.set(5)
        assertEquals(RunnerCheck.Inconclusive, RunnerFailures.check(client()))
    }
}
