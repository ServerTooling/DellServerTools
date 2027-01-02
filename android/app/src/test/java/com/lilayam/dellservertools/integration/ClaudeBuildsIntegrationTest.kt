package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.BuildsPane
import com.lilayam.dellservertools.core.claude.ClaudeBuilds
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.ClaudeSpec
import com.lilayam.dellservertools.core.claude.PermissionMode
import com.lilayam.dellservertools.core.claude.PushResult
import com.lilayam.dellservertools.core.claude.RunGroup
import com.lilayam.dellservertools.core.claude.RunStatus
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.core.claude.SpecApproval
import com.lilayam.dellservertools.core.claude.SpecBuild
import com.lilayam.dellservertools.testing.FakeAgentBuilds
import com.lilayam.dellservertools.testing.FakeClaudeHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Specs, approvals and builds through the shared [ClaudeBuilds] against the fake agent. */
class ClaudeBuildsIntegrationTest {
    private lateinit var agent: FakeClaudeHost
    private lateinit var client: ClaudeHostClient
    private lateinit var builds: ClaudeBuilds
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val spec = FakeAgentBuilds.Spec("myproject", "2026-01-31-dark-mode-design.md", "Dark mode", "# Dark mode\n## Goal\nDark.\n")
    private val state get() = builds.state.value

    @BeforeEach
    fun setUp() {
        agent = FakeClaudeHost().apply { builds.enabled = true; builds.specs += spec }
        val secret = ClaudeSigner.newSecret()
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        client = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
        builds = ClaudeBuilds(scope, pollMs = 20)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        agent.close()
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 20_000
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what: $state")
            Thread.sleep(5)
        }
    }

    private fun read() {
        builds.open(client)
        waitFor("the list") { state.specs.isNotEmpty() }
        builds.showSpec(state.specs.single())
        waitFor("the text") { state.reading != null }
    }

    @Test
    fun `an older agent has no builds`() {
        assertTrue(client.info().hasRuns)
        agent.builds.enabled = false
        assertFalse(client.info().hasRuns)
    }

    @Test
    fun `reads, approves, builds, answers and follows a build to its end`() {
        read()
        builds.approve()
        builds.build()
        assertEquals(emptyList<Any>(), agent.builds.posts, "nothing before every section was shown")
        builds.section(1)
        builds.approve()
        waitFor("the approval") { state.reading?.spec?.approval == SpecApproval.APPROVED && !state.busy }
        assertEquals(emptyList<Any>(), agent.builds.runs, "approving starts nothing")
        builds.build()
        waitFor("the build") { state.run != null }
        val (path, body) = agent.builds.posts.last()
        assertEquals("runs", path)
        assertEquals(setOf("folder", "spec"), body.keySet())

        val run = agent.builds.runs.single()
        run.events += "assistant" to "Planning it."
        run.done = 1
        run.ask = "npm test"
        waitFor("the question") { state.run?.asks?.size == 1 && state.run?.done == 1 && state.events.size == 1 && !state.busy }
        builds.setMode(PermissionMode.AUTO)
        waitFor("the mode") { state.run?.mode == PermissionMode.AUTO && !state.busy }
        builds.answer(state.run!!.asks.single(), allow = false)
        waitFor("the answer") { state.run?.asks?.isEmpty() == true }
        assertFalse(agent.builds.posts.last().second.getBoolean("allow"))

        run.events += "error" to "usage limit"
        run.end("failed", "usage limit")
        waitFor("the end") { state.complete && state.events.size == 2 && !state.busy }
        assertEquals(RunStatus.FAILED to RunGroup.ATTENTION, state.run?.let { it.status to it.group })
        assertEquals(1500L to 10_000L, state.run?.let { it.tokensWritten to it.tokensRead })
        builds.dismiss()
        waitFor("history") { state.run?.group == RunGroup.HISTORY }
        assertTrue(builds.back())
        waitFor("the list") { state.runs(RunGroup.HISTORY).size == 1 }
        assertFalse(builds.back())
    }

    @Test
    fun `a design being built or built already is not built again by a plain tap`() {
        spec.approvedHash = spec.hash
        val running = FakeAgentBuilds.Run("00000000000000ff", spec.folder, spec.title, spec.name, spec.hash)
        agent.builds.runs += running
        read()
        assertEquals(SpecBuild.BUILDING, state.reading?.spec?.build)
        assertEquals("Building now", state.reading?.spec?.stateLabel)
        builds.build()
        builds.build(again = true)
        assertEquals(emptyList<Any>(), agent.builds.posts, "nothing is started while it is being built")

        running.end("done")
        waitFor("the page to see it built") { state.reading?.spec?.build == SpecBuild.BUILT }
        builds.build()
        assertEquals(emptyList<Any>(), agent.builds.posts, "a built design needs Build again")
        assertEquals("already_built", runCatching { client.startRun(spec.folder, spec.name) }
            .exceptionOrNull().let { (it as com.lilayam.dellservertools.core.claude.ClaudeApiException).code })
        assertTrue(builds.back())
        waitFor("the list") { state.built.isNotEmpty() }
        assertEquals(listOf(spec.name) to emptyList<String>(), state.built.map { it.spec } to state.designs.map { it.spec })

        builds.showSpec(state.built.single())
        waitFor("the text") { state.reading != null }
        builds.openLastRun()
        assertEquals(BuildsPane.Run(running.id), state.pane)
        builds.back()
        builds.showSpec(state.built.single())
        waitFor("the text") { state.reading != null }
        builds.build(again = true)
        waitFor("the new build") { state.run != null && state.run?.id != running.id }
        assertTrue(agent.builds.posts.last().second.getBoolean("again"))

        // A changed text was never built: it is approved again and built with a plain tap.
        agent.builds.runs.last().end("done")
        spec.text += "More.\n"
        spec.approvedHash = spec.hash
        builds.back()
        waitFor("the list") { state.designs.map { it.spec } == listOf(spec.name) }
    }

    @Test
    fun `a build whose push failed is pushed again, and the project's switch is set`() {
        val run = FakeAgentBuilds.Run("00000000000000ff", "myproject", "Dark mode").apply {
            done = 3
            end("done")
            push = FakeAgentBuilds.pushFailed("rejected")
        }
        agent.builds.runs += run
        agent.builds.remoteAccepts = false
        builds.open(client, run.id)
        waitFor("the build") { state.complete }
        assertEquals(PushResult.PUSH_FAILED to "Push again", state.run?.push?.let { it.result to it.action })
        builds.push()
        waitFor("the second try") { agent.builds.posts.size == 1 && !state.busy }
        assertEquals(PushResult.PUSH_FAILED, state.run?.push?.result)
        agent.builds.remoteAccepts = true
        builds.push()
        waitFor("the push") { state.run?.push?.result == PushResult.PUSHED && !state.busy }
        assertEquals(listOf("runs/${run.id}/push", "runs/${run.id}/push"), agent.builds.posts.map { it.first })
        assertEquals(FakeAgentBuilds.PR_URL, state.run?.push?.prUrl)

        assertTrue(builds.back())
        builds.showSpec(spec.let { ClaudeSpec(it.folder, it.name, it.title, it.hash, SpecApproval.NEW, null) })
        waitFor("the text") { state.reading?.spec?.push == true }
        builds.setPush(false)
        waitFor("the switch") { state.reading?.spec?.push == false && !state.busy }
        val (path, body) = agent.builds.posts.last()
        assertEquals("specs/settings" to setOf("folder", "push"), path to body.keySet())
        assertEquals("myproject" to false, body.getString("folder") to body.getBoolean("push"))
        assertFalse(spec.push)
    }

    @Test
    fun `a spec that changed is shown again from its start`() {
        read()
        builds.section(1)
        spec.text = "# Dark mode\n## Goal\nSomething else.\n"
        builds.approve()
        waitFor("the new text") { state.reading?.spec?.text?.contains("Something else") == true }
        assertEquals(0, state.reading?.furthest)
        assertTrue("changed" in state.actionError.orEmpty())
        assertNull(spec.approvedHash)

        builds.section(1)
        waitFor("idle") { !state.busy }
        builds.approve()
        waitFor("the approval") { state.reading?.spec?.approval == SpecApproval.APPROVED && !state.busy }
        spec.text += "And more."
        builds.build()
        waitFor("a third reading") { state.reading?.spec?.approval == SpecApproval.CHANGED }
        assertEquals(emptyList<Any>(), agent.builds.runs)
    }

    @Test
    fun `opens straight at a build, and a lost PC keeps what was shown`() {
        val run = FakeAgentBuilds.Run("00000000000000ff", "myproject", "Dark mode")
        agent.builds.runs += run
        builds.open(client, run.id)
        waitFor("the build") { state.run?.id == run.id }
        assertEquals(BuildsPane.Run(run.id), state.pane)
        agent.builds.enabled = false
        waitFor("the error") { state.error != null }
        assertEquals(run.id, state.run?.id)
    }

    @Test
    fun `a build that needs you never links to a folder's Remote Control`() {
        agent.hasSessionState = true
        agent.startRemoteControl("myproject")
        agent.liveSessions += FakeClaudeHost.Live("s1", "myproject", "Build: Dark mode", "needs_you", "input", "usage limit", 1.5, run = "00000000000000ff")
        val s = client.sessionsState().single()
        assertEquals("00000000000000ff", s.run)
        val folders: List<ClaudeFolder> = client.folders().folders
        assertNull(SessionAlerts.link(s, folders))
        assertTrue(SessionAlerts.link(s.copy(run = null), folders) != null)
    }
}
