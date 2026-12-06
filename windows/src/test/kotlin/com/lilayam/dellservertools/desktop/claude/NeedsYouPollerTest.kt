package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.testing.FakeClaudeHost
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

/** The tray alerts against FakeClaudeHost: one per wait, "Finished" batched, clicks, and older agents left alone. */
class NeedsYouPollerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var agent: FakeClaudeHost
    private lateinit var client: ClaudeHostClient
    private val profile = ServerProfile(id = "pc1", type = ServerType.LINUX_CLAUDE, name = "pc", host = "127.0.0.1", username = "")
    private val shown = CopyOnWriteArrayList<DesktopAlert>()
    private lateinit var poller: NeedsYouPoller

    @BeforeTest
    fun setUp() {
        agent = FakeClaudeHost()
        agent.hasSessionState = true
        val secret = ClaudeSigner.newSecret()
        ClaudeHostClient.pair("127.0.0.1", agent.port, "WIN-test", secret, "123456")
        client = ClaudeHostClient("127.0.0.1", agent.port, "WIN-test", secret)
        poller = NeedsYouPoller(scope, hosts = { listOf(profile to client) }, notify = { shown += it }, nowSeconds = { 1_700_000_000L })
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        agent.close()
    }

    @Test
    fun `a wait is announced once, with the Remote Control link a click opens`() {
        agent.startRemoteControl("myproject")
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "permission", "Bash: npm test", 1.0)
        poller.pollOnce()
        poller.pollOnce()
        val a = shown.single()
        assertEquals(DesktopAlert.Kind.NEEDS_YOU, a.kind)
        assertEquals("Fix the login bug needs you", a.title)
        assertEquals("Permission: Bash: npm test\nmyproject · mypc", a.text)
        assertEquals("https://claude.ai/code/session_myproject", a.link)

        val opened = mutableListOf<String>()
        assertTrue(poller.openLast { opened += it; true })
        assertEquals(listOf("https://claude.ai/code/session_myproject"), opened)
        assertNull(poller.openRequest.value)
    }

    @Test
    fun `without a link a click asks for the PC's Control Deck`() {
        agent.liveSessions += FakeClaudeHost.Live("t1", null, "scratch", "needs_you", "question", "Which branch?", null)
        poller.pollOnce()
        assertNull(shown.single().link)
        assertFalse(poller.openLast { error("nothing to browse") })
        assertEquals("pc1", poller.openRequest.value)
        poller.consumeOpen()
        assertNull(poller.openRequest.value)
    }

    @Test
    fun `finished sessions come as one batched notification`() {
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "working")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "working")
        poller.pollOnce()
        assertTrue(shown.isEmpty())
        agent.liveSessions.clear()
        agent.liveSessions += FakeClaudeHost.Live("a", "myproject", "Write the docs", "idle")
        agent.liveSessions += FakeClaudeHost.Live("b", "myproject", "Fix the tests", "gone")
        poller.pollOnce()
        val a = shown.single()
        assertEquals(DesktopAlert.Kind.FINISHED, a.kind)
        assertEquals("2 Claude sessions finished", a.title)
        assertEquals("Fix the tests (mypc), Write the docs (mypc)", a.text)
    }

    @Test
    fun `what the Control Deck showed is not announced`() {
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1.0)
        poller.seen("pc1", client.sessionsState())
        poller.pollOnce()
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `an agent without session_state is not asked`() {
        agent.hasSessionState = false
        poller.pollOnce()
        assertEquals(0, agent.liveReads)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `an unreachable PC doesn't stop the others`() {
        val dead = ClaudeHostClient("127.0.0.1", 1, "WIN-test", ClaudeSigner.newSecret())
        val other = profile.copy(id = "pc0")
        val p = NeedsYouPoller(scope, hosts = { listOf(other to dead, profile to client) }, notify = { shown += it })
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Fix the login bug", "needs_you", "input", null, 1.0)
        p.pollOnce()
        assertEquals("pc1", shown.single().profileId)
    }
}
