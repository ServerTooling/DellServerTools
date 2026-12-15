package com.lilayam.dellservertools.desktop.logs

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.ClaudePairingController
import com.lilayam.dellservertools.desktop.waitFor
import com.lilayam.dellservertools.testing.FakeClaudeHost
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** This computer's log for Grafana Loki: the store, shipping (errors soon, periodic), and the Logs screen's controller. */
class LogsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var dir: File
    private lateinit var services: Services

    @BeforeTest
    fun setUp() {
        AppLog.reset()
        dir = Files.createTempDirectory("dst-logs").toFile()
        services = Services.open(dir)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        AppLog.reset()
    }

    private val settings = LokiSettings("https://logs.example.org", "12345", "glc_example-token")

    @Test
    fun `the token is kept only in the encrypted store, never in loki json`() {
        services.logs.store.save(settings)
        val json = File(dir, "loki.json").readText()
        assertFalse(json.contains("glc_example-token"), json)
        assertEquals(settings, Services.open(dir).logs.store.load())
        assertTrue(services.logs.store.enabled)
        services.logs.store.save(null)
        assertFalse(services.logs.store.enabled)
        assertEquals("", services.logs.store.load().token)
    }

    @Test
    fun `errors are spooled scrubbed, shipped soon after, and a refused token is reported`() {
        val bodies = CopyOnWriteArrayList<String>()
        var status = 204
        val logs = DesktopLogs(DesktopLogs.spoolFor(dir), LokiStore(File(dir, "loki.json"), services.secrets), host = "WIN-test",
            send = { _, body -> bodies += body; status }, periodMs = 60_000, soonMs = 100)
        logs.store.save(settings)
        logs.install(scope)
        AppLog.error("claude", "Couldn't reach owner@example.com with token=abc123secret")
        waitFor("sent") { bodies.isNotEmpty() }
        val body = bodies.first()
        assertTrue(body.contains("dellservertools-app") && body.contains("WIN-test"), body)
        assertFalse(body.contains("owner@example.com") || body.contains("abc123secret"), body)
        waitFor("spool empty") { logs.spool.size() == 0 }
        assertNull(logs.store.lastError)
        assertTrue(logs.store.lastOk > 0)

        status = 401
        AppLog.warn("runners", "something else")
        val r = logs.ship()
        assertEquals("Loki refused the user or token (401).", r.error)
        assertEquals(r.error, logs.store.lastError)
    }

    @Test
    fun `nothing is shipped or kept forever while logs are off`() {
        val bodies = CopyOnWriteArrayList<String>()
        val logs = DesktopLogs(DesktopLogs.spoolFor(dir), LokiStore(File(dir, "loki.json"), services.secrets),
            send = { _, body -> bodies += body; 204 }, soonMs = 50)
        logs.install(scope)
        AppLog.error("claude", "one")
        Thread.sleep(300)
        assertTrue(bodies.isEmpty())
        assertEquals(1, logs.spool.size())
    }

    @Test
    fun `saving sets up every paired Linux PC, turning off clears them, and an old agent is named`() {
        val agent = FakeClaudeHost().apply { hasLogs = true }
        val old = FakeClaudeHost()
        try {
            pair(agent, "pc")
            pair(old, "old")
            val c = LogsController(scope, services)
            c.save("https://logs.example.org/", "12345", "glc_example-token")
            waitFor("PCs answered") { c.state.value.pcs.size == 2 && !c.state.value.busy }
            assertEquals(Triple("https://logs.example.org", "12345", "glc_example-token"), agent.logsConfig)
            val byName = c.state.value.pcs.associateBy { it.name }
            assertEquals(true, byName.getValue("pc").ok)
            assertTrue(byName.getValue("old").status.contains("too old"), byName.getValue("old").status)
            assertTrue(c.state.value.configured)

            c.turnOff()
            waitFor("cleared") { agent.logsConfig == null && !c.state.value.busy }
            assertFalse(c.state.value.configured)
        } finally {
            agent.close()
            old.close()
        }
    }

    @Test
    fun `a bad form is explained and nothing is saved`() {
        val c = LogsController(scope, services)
        c.save("http://logs.example.org", "", "tok")
        assertEquals("The Loki URL must start with https://.", c.state.value.formError)
        assertFalse(services.logs.store.enabled)
    }

    private fun pair(agent: FakeClaudeHost, name: String) {
        val c = ClaudePairingController(scope, services, deviceName = { "WIN-$name" })
        var done: String? = null
        c.save(ServerProfile(type = ServerType.LINUX_CLAUDE, name = name, host = "127.0.0.1", username = "", port = agent.port), "123456") { done = it }
        waitFor("paired $name") { done != null }
    }
}
