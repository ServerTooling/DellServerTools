package com.lilayam.dellservertools.desktop.runners

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.PinnedTls
import com.lilayam.dellservertools.desktop.ProxmoxController
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.DesktopAlert
import com.lilayam.dellservertools.testing.FakeProxmox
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The tray alert for runner failures, polling FakeProxmox's pve-runners API over real pinned HTTPS. */
class RunnerFailurePollerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var pve: FakeProxmox
    private lateinit var services: Services
    private lateinit var profile: ServerProfile
    private val alerts = CopyOnWriteArrayList<DesktopAlert>()

    @BeforeTest
    fun setUp() {
        pve = FakeProxmox()
        pve.runners.statusWarnings = emptyList()
        services = Services.open(Files.createTempDirectory("dst-runner-alerts").toFile())
        profile = ServerProfile(
            type = ServerType.PROXMOX, name = "pve", host = "127.0.0.1", username = "root", port = pve.port,
            runnersPort = pve.port, rememberPassword = true,
        )
        services.save(profile, "s3cret")
        services.trust.save(ProxmoxController.tlsId(profile), PinnedTls.fingerprint(pve.certificate.certificate))
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        pve.close()
    }

    private fun poller() = RunnerFailurePoller(scope, services.runnerWatch,
        hosts = { RunnerFailurePoller.hosts(services, services.runnerWatch) }, notify = { alerts += it })

    @Test
    fun `a host is only polled once the Runners screen has read its status`() {
        pve.runners.statusPending = listOf("9000 (runner service failed)")
        poller().pollOnce()
        assertTrue(alerts.isEmpty())
        services.runnerWatch.startWatching(profile.id)
        poller().pollOnce()
        assertEquals(1, alerts.size)
    }

    @Test
    fun `a new failure alerts once and an unreachable host does not count`() {
        services.runnerWatch.startWatching(profile.id)
        val p = poller()
        p.pollOnce()
        assertTrue(alerts.isEmpty())

        pve.runners.statusPending = listOf("9000 (runner service failed)")
        p.pollOnce()
        p.pollOnce()
        assertEquals(1, alerts.size)
        assertEquals(DesktopAlert.Kind.RUNNER_FAILURE, alerts.single().kind)
        assertEquals("A runner failed", alerts.single().title)
        assertEquals(profile.id, alerts.single().profileId)

        // The service goes away and comes back with the same failure: still the one alert.
        val port = pve.port
        pve.runners.statusFailure = null
        services.save(profile.copy(port = 1, runnersPort = 1), null)
        p.pollOnce()
        services.save(profile.copy(port = port, runnersPort = port), null)
        p.pollOnce()
        assertEquals(1, alerts.size)
    }

    @Test
    fun `the watch list survives a restart`() {
        services.runnerWatch.startWatching(profile.id)
        val reopened = RunnerWatchStore(com.lilayam.dellservertools.core.JsonFileStore(java.io.File(services.dataDir!!, "runner-alerts.json")))
        assertTrue(reopened.watch().watching(profile.id))
        assertFalse(reopened.watch().watching("other"))
    }
}
