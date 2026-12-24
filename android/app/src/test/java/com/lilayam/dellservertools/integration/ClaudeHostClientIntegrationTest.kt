package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.LiveState
import com.lilayam.dellservertools.core.claude.NeedsYouReason
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.testing.FakeClaudeHost
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Drives [ClaudeHostClient] against a fake Benchyard Agent over real HTTP: pairing, signing, folders, actions. */
class ClaudeHostClientIntegrationTest {
    private lateinit var agent: FakeClaudeHost
    private val secret = ClaudeSigner.newSecret()

    @BeforeEach
    fun setUp() {
        agent = FakeClaudeHost()
    }

    @AfterEach
    fun tearDown() = agent.close()

    private fun paired(clock: () -> Long = { System.currentTimeMillis() / 1000 }): ClaudeHostClient {
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        return ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret, clock)
    }

    @Test
    fun `pairing hands over the secret once, with the code`() {
        val info = ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, " 123456 ")
        assertEquals("mypc", info.hostname)
        assertEquals("1.0.0", info.agentVersion)
        assertEquals(secret, agent.devices["Pixel-test"])
        val request = agent.server.takeRequest()
        assertEquals("claude-rc-web", request.getHeader("X-Requested-With"))
        // Pairing is the one unsigned call: the code is the proof.
        assertEquals(null, request.getHeader("X-CC-Signature"))
        val sent = JSONObject(request.body.readUtf8())
        assertEquals("123456", sent.getString("code"))
        assertEquals(secret, sent.getString("secret"))

        val again = assertThrows<ClaudeApiException> {
            ClaudeHostClient.pair("127.0.0.1", agent.port, "Other", ClaudeSigner.newSecret(), "123456")
        }
        assertEquals(403, again.httpStatus)
        assertEquals("bad_code", again.code)
    }

    @Test
    fun `a PC that answers a moment late is retried instead of failing`() {
        // Coming back to the app (or the PC waking) can leave the network unusable for a second or two.
        val port = java.net.ServerSocket(0).use { it.localPort }
        val late = java.util.concurrent.CompletableFuture<FakeClaudeHost>()
        Thread {
            Thread.sleep(800)
            late.complete(FakeClaudeHost(port))
        }.start()
        try {
            val info = ClaudeHostClient.pair("127.0.0.1", port, "Pixel-test", secret, "123456")
            assertEquals("mypc", info.hostname)
            val c = ClaudeHostClient("127.0.0.1", port, "Pixel-test", secret)
            assertEquals("myproject", c.folders().folders.first().name)
        } finally {
            late.get().close()
        }
    }

    @Test
    fun `a PC that stays unreachable still fails within seconds`() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val started = System.nanoTime()
        assertThrows<java.net.ConnectException> {
            ClaudeHostClient("127.0.0.1", port, "Pixel-test", secret).info()
        }
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue(seconds in 4.5..10.0, "gave up after $seconds s")
    }

    @Test
    fun `every request is signed and carries the CSRF header on POSTs`() {
        val c = paired()
        agent.server.takeRequest() // the pairing
        assertEquals("mypc", c.info().hostname)
        val get = agent.server.takeRequest()
        assertEquals("Pixel-test", get.getHeader("X-CC-Device"))
        assertTrue(Regex("[0-9a-f]{64}").matches(get.getHeader("X-CC-Signature")!!))
        assertTrue(Regex("[0-9a-f]{32}").matches(get.getHeader("X-CC-Nonce")!!))

        c.start("myproject")
        val post = agent.server.takeRequest()
        assertEquals("claude-rc-web", post.getHeader("X-Requested-With"))
        assertEquals(JSONObject().put("folder", "myproject").put("action", "start").toString(), post.body.readUtf8())
        assertTrue(agent.refused.isEmpty())
    }

    @Test
    fun `the app version goes on every request when given, and on none when not`() {
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456", appVersion = "1.2.3-debug")
        assertEquals("1.2.3-debug", agent.server.takeRequest().getHeader("X-App-Version"))

        val c = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret, appVersion = "1.2.3-debug")
        c.info()
        assertEquals("1.2.3-debug", agent.server.takeRequest().getHeader("X-App-Version"))
        c.start("myproject")
        assertEquals("1.2.3-debug", agent.server.takeRequest().getHeader("X-App-Version"))
        // Not part of the signature: the fake agent checks every signature and refused none.
        assertTrue(agent.refused.isEmpty())

        val bare = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
        bare.info()
        assertNull(agent.server.takeRequest().getHeader("X-App-Version"))
    }

    @Test
    fun `folders and every action`() {
        val c = paired()
        val folders = c.folders()
        assertEquals(listOf("myproject", "waiting-one"), folders.folders.map { it.name })
        assertEquals(ClaudeHealth.INPUT_REQUIRED, folders.folders[1].health)
        assertEquals("claude-sonnet-5-5", folders.defaults.model)

        val started = c.start("myproject")
        assertEquals(ClaudeHealth.ONLINE, started.status.health)
        assertEquals("https://claude.ai/code/session_myproject", started.status.link)
        assertEquals(ClaudeHealth.ONLINE, c.sendKey("waiting-one", ClaudeKey.YES).status.health)
        assertTrue(c.setAutostart("myproject", true).status.autostart)
        assertEquals("line one\nline two", c.log("myproject").output)
        assertEquals(ClaudeHealth.OFFLINE, c.stop("myproject").status.health)
        assertEquals(ClaudeHealth.ONLINE, c.restart("myproject").status.health)
        assertEquals(
            listOf("myproject start", "waiting-one key y", "myproject autostart true", "myproject log", "myproject stop", "myproject restart"),
            agent.actions.toList(),
        )
    }

    @Test
    fun `create and its validation errors`() {
        val c = paired()
        assertEquals("newrepo", c.clone("owner/newrepo").status.name)
        assertEquals("fresh", c.newFolder("fresh").status.name)
        val bad = assertThrows<ClaudeApiException> { c.clone("not a repo") }
        assertEquals("bad_repo", bad.code)
        val exists = assertThrows<ClaudeApiException> { c.newFolder("myproject") }
        assertEquals(409, exists.httpStatus)
    }

    @Test
    fun `host health and each running session's use, and none from an older agent`() {
        val c = paired()
        val stats = c.stats()!!
        assertEquals(16, stats.host.cores)
        assertEquals(12.5, stats.host.cpuPercent)
        assertEquals(90_061L, stats.host.uptimeSeconds)
        assertEquals(listOf("waiting-one"), stats.sessions.map { it.name })  // myproject is down
        assertEquals(7_500L, stats.session("waiting-one")!!.ageSeconds)

        agent.hasStats = false
        assertNull(c.stats())
        assertTrue(agent.refused.isEmpty())
    }

    @Test
    fun `update check and update`() {
        val c = paired()
        val check = c.checkUpdate()
        assertTrue(check.available)
        assertEquals("1.1.0", check.latest)
        val done = c.update()
        assertTrue(done.updated)
        assertEquals("1.1.0", c.info().agentVersion)
        assertFalse(c.checkUpdate().available)
    }

    @Test
    fun `an unpaired or revoked phone, a wrong secret and a bad clock are refused`() {
        val stranger = ClaudeHostClient("127.0.0.1", agent.port, "Stranger", secret)
        assertEquals("unknown_device", assertThrows<ClaudeApiException> { stranger.info() }.code)

        paired()
        val wrong = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", ClaudeSigner.newSecret())
        assertEquals("bad_signature", assertThrows<ClaudeApiException> { wrong.info() }.code)

        val late = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret, clock = { System.currentTimeMillis() / 1000 - 600 })
        assertEquals("skew", assertThrows<ClaudeApiException> { late.folders() }.code)

        agent.devices.remove("Pixel-test")
        val revoked = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
        val e = assertThrows<ClaudeApiException> { revoked.info() }
        assertEquals(401, e.httpStatus)
        assertEquals("unknown_device", e.code)
    }

    @Test
    fun `info reports an API key in the agent's environment`() {
        val c = paired()
        assertFalse(c.info().apiKeyPresent)
        agent.apiKeyPresent = true
        assertTrue(c.info().apiKeyPresent)
    }

    @Test
    fun `sessions state is advertised, signed and parsed, and drives the alert decision`() {
        val c = paired()
        assertFalse(c.info().hasSessionState)
        agent.hasSessionState = true
        assertTrue(c.info().hasSessionState)
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission",
            "Bash: npm test", 1_700_000_100.0)
        agent.liveSessions += FakeClaudeHost.Live("s2", null, "scratch", "working")

        val live = c.sessionsState()
        assertEquals(listOf("s1", "s2"), live.map { it.sessionId })
        assertEquals(NeedsYouReason.PERMISSION, live[0].reason)
        assertEquals("Bash: npm test", live[0].question)
        assertEquals(LiveState.WORKING, live[1].state)
        assertNull(live[1].folder)
        assertEquals(1, agent.liveReads)

        val first = SessionAlerts.decide(com.lilayam.dellservertools.core.claude.AlertMemory(), live)
        assertEquals(listOf("s1"), first.notify.map { it.sessionId })
        agent.liveSessions.clear()
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "working")
        agent.liveSessions += FakeClaudeHost.Live("s2", null, "scratch", "idle")
        val next = SessionAlerts.decide(first.memory, c.sessionsState())
        assertEquals(listOf("s1"), next.clear)
        assertEquals(listOf("s2"), next.finished.map { it.sessionId })
    }

    @Test
    fun `an agent without sessions state answers 404`() {
        val c = paired()
        assertEquals(404, assertThrows<ClaudeApiException> { c.sessionsState() }.httpStatus)
    }
}
