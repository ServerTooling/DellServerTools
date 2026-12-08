package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.DeckInputs
import com.lilayam.dellservertools.core.claude.FolderPrefsChange
import com.lilayam.dellservertools.core.claude.FolderPrefsWatch
import com.lilayam.dellservertools.testing.FakeClaudeHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Folder preferences end to end: the client and the watch against the fake agent (the real one is in the contract test). */
class ClaudeFolderPrefsIntegrationTest {
    private lateinit var agent: FakeClaudeHost
    private lateinit var client: ClaudeHostClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @BeforeEach
    fun setUp() {
        agent = FakeClaudeHost()
        val secret = ClaudeSigner.newSecret()
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        client = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
    }

    @AfterEach
    fun tearDown() = agent.close()

    private fun waitFor(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < until) { "timed out waiting for $what" }
            Thread.sleep(20)
        }
    }

    private fun inputs() = DeckInputs(client.folders().folders)

    @Test
    fun `the feature flag is read from info, and a client without it never asks`() {
        assertFalse(client.info().hasFolderPrefs)
        agent.hasFolderPrefs = true
        assertTrue(client.info().hasFolderPrefs)
    }

    @Test
    fun `reading and changing the choice sends only changes, and the PC's answer is what comes back`() {
        agent.hasFolderPrefs = true
        agent.addFolder("other")
        var p = client.folderPrefs()
        assertFalse(p.configured)
        p = client.changeFolderPrefs(FolderPrefsChange(init = listOf("myproject"), pin = listOf("myproject")))
        assertEquals(true, p.configured)
        assertEquals(listOf("myproject"), p.shown)
        assertEquals(listOf("myproject"), p.pinned)
        p = client.changeFolderPrefs(FolderPrefsChange(show = listOf("other"), unpin = listOf("myproject")))
        assertEquals(listOf("myproject", "other"), p.shown)
        assertEquals(emptyList<String>(), p.pinned)
        assertEquals(setOf("show", "unpin"), agent.prefsPosts.last().keys().asSequence().toSet())
    }

    @Test
    fun `unknown folder names are refused and nothing changes`() {
        agent.hasFolderPrefs = true
        val e = assertThrows<ClaudeApiException> { client.changeFolderPrefs(FolderPrefsChange(show = listOf("myproject", "nope"))) }
        assertEquals("unknown_folder", e.code)
        assertTrue(agent.shown.isEmpty())
    }

    @Test
    fun `the first time a PC is seen, folders with sessions or recent use are chosen and sent once`() {
        agent.hasFolderPrefs = true
        agent.addFolder("recent", lastUsed = System.currentTimeMillis() / 1000 - 3600)
        agent.addFolder("ancient", lastUsed = 1_000_000)
        agent.addFolder("never")
        val watch = FolderPrefsWatch(scope) { client }
        watch.refresh(client.info(), ::inputs)
        waitFor("the first-time choice") { watch.state.value.prefs?.configured == true }
        // waiting-one asks for an answer, so it counts as a session; ancient and never don't.
        assertEquals(listOf("waiting-one", "recent"), watch.state.value.prefs!!.shown)
        assertTrue(watch.state.value.editable)
        // A second device doing the same first look changes nothing.
        val second = FolderPrefsWatch(scope) { client }
        second.refresh(client.info(), ::inputs)
        waitFor("the second read") { second.state.value.prefs != null }
        assertEquals(watch.state.value.prefs!!.shown, second.state.value.prefs!!.shown)
        assertEquals(1, agent.prefsPosts.size)
    }

    @Test
    fun `with no session and no recent use every folder is shown, not an empty page`() {
        agent.hasFolderPrefs = true
        val watch = FolderPrefsWatch(scope) { client }
        // myproject is offline and unused; waiting-one is the only one with something going on
        agent.setHealth("waiting-one", "down")
        watch.refresh(client.info(), ::inputs)
        waitFor("the choice") { watch.state.value.prefs?.configured == true }
        assertEquals(listOf("myproject", "waiting-one"), watch.state.value.prefs!!.shown)
    }

    @Test
    fun `pin, hide and show are on screen at once and then settle on the PC's answer`() {
        agent.hasFolderPrefs = true
        val watch = FolderPrefsWatch(scope) { client }
        watch.refresh(client.info(), ::inputs)
        waitFor("the choice") { watch.state.value.prefs?.configured == true }
        watch.pin("myproject")
        assertTrue(watch.state.value.prefs!!.isPinned("myproject"))  // before the PC answered
        waitFor("the pin on the PC") { "myproject" in agent.pinned }
        watch.hide("myproject")
        waitFor("the hide on the PC") { "myproject" !in agent.shown }
        assertFalse(agent.pinned.contains("myproject"))
        watch.show("myproject")
        waitFor("the show") { "myproject" in agent.shown }
        waitFor("the answer") { watch.state.value.prefs?.isShown("myproject") == true && watch.state.value.prefs?.isPinned("myproject") == false }
    }

    @Test
    fun `another device's change is picked up on the next read`() {
        agent.hasFolderPrefs = true
        val watch = FolderPrefsWatch(scope) { client }
        watch.refresh(client.info(), ::inputs)
        waitFor("the choice") { watch.state.value.prefs?.configured == true }
        client.changeFolderPrefs(FolderPrefsChange(hide = listOf("myproject")))
        watch.refresh(client.info(), ::inputs)
        waitFor("the other device's hide") { watch.state.value.prefs?.isShown("myproject") == false }
    }

    @Test
    fun `an older agent has no choice so nothing is read and the view stays on every folder`() {
        val watch = FolderPrefsWatch(scope) { client }
        watch.refresh(client.info(), ::inputs)
        Thread.sleep(200)
        assertNull(watch.state.value.prefs)
        assertFalse(watch.state.value.editable)
        assertTrue(agent.prefsPosts.isEmpty())
    }

    @Test
    fun `a failing PC leaves the last good choice shown and says so`() {
        agent.hasFolderPrefs = true
        val watch = FolderPrefsWatch(scope) { client }
        watch.refresh(client.info(), ::inputs)
        waitFor("the choice") { watch.state.value.prefs?.configured == true }
        agent.prefsFailure = 500
        watch.hide("myproject")
        waitFor("the failure") { watch.state.value.failed }
        assertNotNull(watch.state.value.prefs)
    }

    @Test
    fun `a folder made from the app starts shown, and one that just appeared starts hidden`() {
        agent.hasFolderPrefs = true
        client.changeFolderPrefs(FolderPrefsChange(init = listOf("myproject")))
        agent.addFolder("by-hand")
        client.newFolder("from-app")
        val p = client.folderPrefs()
        assertEquals(listOf("myproject", "from-app"), p.shown)
        assertFalse(p.isShown("by-hand"))
    }

    @Test
    fun `folders report when they were last used`() {
        agent.addFolder("used", lastUsed = 1_700_000_000L)
        val by = client.folders().folders.associateBy { it.name }
        assertEquals(1_700_000_000L, by.getValue("used").lastUsed)
        assertNull(by.getValue("myproject").lastUsed)
    }
}
