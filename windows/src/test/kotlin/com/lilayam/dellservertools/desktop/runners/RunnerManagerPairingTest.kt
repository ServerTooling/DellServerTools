package com.lilayam.dellservertools.desktop.runners

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.ClaudeAccess
import com.lilayam.dellservertools.desktop.claude.ClaudePairingController
import com.lilayam.dellservertools.desktop.storage.SecretKind
import com.lilayam.dellservertools.desktop.waitFor
import com.lilayam.dellservertools.testing.FakeRunnerManager
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A GitHub runner manager as its own device: pairing through the shared controller, then signed runners calls. */
class RunnerManagerPairingTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var manager: FakeRunnerManager
    private lateinit var dir: File
    private lateinit var services: Services

    @BeforeTest
    fun setUp() {
        manager = FakeRunnerManager()
        dir = Files.createTempDirectory("dst-manager").toFile()
        services = Services.open(dir)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        manager.close()
    }

    private fun newManager() =
        ServerProfile(type = ServerType.RUNNER_MANAGER, name = "runners", host = "127.0.0.1", username = "", port = manager.port)

    @Test
    fun `pairing a runner manager stores its secret and its runners calls are signed`() {
        val c = ClaudePairingController(scope, services, deviceName = { "WIN-test" })
        var message: String? = null
        c.save(newManager(), "123456") { message = it }
        waitFor("paired") { message != null }
        assertEquals("Paired with mypc as WIN-test.", message)
        val p = services.profiles.value.single()
        val secret = services.secrets.load(p.id, SecretKind.CLAUDE_DEVICE)!!
        assertEquals(secret, manager.devices["WIN-test"])
        assertFalse(File(dir, "profiles.json").readText().contains(secret))
        assertNull(ClaudeAccess.client(services, p), "not a Claude agent")
        assertEquals("build-30", ClaudeAccess.managerClient(services, p)!!.status().version)
        assertTrue(manager.refused.isEmpty())
    }

    @Test
    fun `a wrong code names the manager's own pair command`() {
        val c = ClaudePairingController(scope, services, deviceName = { "WIN-test" })
        c.save(newManager(), "000000") { error("must not finish") }
        waitFor("error") { c.state.value.error != null }
        assertTrue(c.state.value.error!!.contains("gh-runner-manager pair"), c.state.value.error)
        assertTrue(services.profiles.value.isEmpty())
        c.save(newManager(), "") { error("must not finish") }
        assertEquals("Enter the code from `gh-runner-manager pair` on the PC.", c.state.value.error)
    }

    @Test
    fun `failure alerts watch a paired manager`() {
        val c = ClaudePairingController(scope, services, deviceName = { "WIN-test" })
        var done = false
        c.save(newManager(), "123456") { done = true }
        waitFor("paired") { done }
        val p = services.profiles.value.single()
        services.runnerWatch.startWatching(p.id)
        val hosts = RunnerFailurePoller.hosts(services, services.runnerWatch)
        assertEquals(listOf(p.id), hosts.map { it.first.id })
        assertEquals("build-30", hosts.single().second.status().version)
    }
}
