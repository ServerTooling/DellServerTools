package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.FolderPrefsChange
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Folder preferences against the real agent, so the client and linux-agent/API.md stay in step. */
class ClaudeFolderPrefsContractTest {
    private lateinit var agent: RealAgent

    @BeforeEach
    fun setUp() {
        agent = RealAgent()
    }

    @AfterEach
    fun tearDown() {
        if (::agent.isInitialized) agent.close()
    }

    @Test
    fun `the real agent advertises folder prefs, keeps changes and refuses unknown folders`() {
        val c = agent.client
        assertTrue(c.info().hasFolderPrefs)
        val folder = c.folders().folders.first().name
        assertFalse(c.folderPrefs().configured)
        assertNull(c.folders().folders.first().lastUsed)  // no conversation yet

        val after = c.changeFolderPrefs(FolderPrefsChange(init = listOf(folder), pin = listOf(folder)))
        assertTrue(after.configured)
        assertEquals(listOf(folder), after.shown)
        assertEquals(listOf(folder), after.pinned)
        assertEquals(after.shown, c.folderPrefs().shown)

        val hidden = c.changeFolderPrefs(FolderPrefsChange(hide = listOf(folder)))
        assertTrue(hidden.shown.isEmpty())
        assertTrue(hidden.pinned.isEmpty())

        val e = assertThrows<ClaudeApiException> { c.changeFolderPrefs(FolderPrefsChange(show = listOf("no-such-folder"))) }
        assertEquals("unknown_folder", e.code)
        assertTrue(c.folderPrefs().shown.isEmpty())
    }

    @Test
    fun `the first-time choice of hundreds of long folder names fits in one request on the real agent`() {
        val c = agent.client
        val names = (1..400).map { "first-time-folder-" + it.toString().padStart(3, '0') + "-" + "x".repeat(38) }
        names.forEach { c.newFolder(it) }
        val listed = c.folders().folders.map { it.name }
        assertTrue(names.all { it in listed })
        // Well over the 4096 bytes every other POST may carry.
        val body = com.lilayam.dellservertools.core.claude.FolderPrefsJson.change(FolderPrefsChange(init = listed))
        assertTrue(body.toString().length > 20_000)
        val after = c.changeFolderPrefs(FolderPrefsChange(init = listed))
        assertTrue(after.configured)
        assertEquals(listed.sorted(), after.shown.sorted())
    }
}
