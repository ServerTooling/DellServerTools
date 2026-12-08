package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FolderPrefsTest {
    private fun prefs(shown: List<String> = emptyList(), pinned: List<String> = emptyList(), configured: Boolean = true) =
        FolderPrefs(configured, shown, pinned, 1)

    @Test
    fun `json round trip of the answer and the request`() {
        val p = FolderPrefsJson.prefs(JSONObject("""{"configured":true,"shown":["a","b"],"pinned":["b"],"revision":7}"""))
        assertEquals(FolderPrefs(true, listOf("a", "b"), listOf("b"), 7), p)
        assertEquals(FolderPrefs(false, emptyList(), emptyList(), 0), FolderPrefsJson.prefs(JSONObject("{}")))
        val body = FolderPrefsJson.change(FolderPrefsChange(init = listOf("a"), show = listOf("b"), pin = listOf("c")))
        assertEquals(setOf("init", "show", "pin"), body.keys().asSequence().toSet())
        assertEquals("""{"shown":["a"]}""", body.getJSONObject("init").toString())
        assertEquals("""["b"]""", body.getJSONArray("show").toString())
        // Empty lists are left out: the request names only what changes.
        assertEquals("{}", FolderPrefsJson.change(FolderPrefsChange()).toString())
    }

    @Test
    fun `the change shown at once matches what the PC does`() {
        var p = prefs(listOf("a"))
        p = FolderPrefsChange(show = listOf("b"), pin = listOf("b", "c")).applyTo(p)
        assertEquals(listOf("a", "b", "c"), p.shown)  // pin also shows
        assertEquals(listOf("b", "c"), p.pinned)
        p = FolderPrefsChange(hide = listOf("b"), unpin = listOf("c")).applyTo(p)
        assertEquals(listOf("a", "c"), p.shown)  // hide also unpins
        assertTrue(p.pinned.isEmpty())
    }

    @Test
    fun `init only counts while nobody has configured the view`() {
        val first = FolderPrefsChange(init = listOf("a", "b")).applyTo(prefs(configured = false))
        assertTrue(first.configured)
        assertEquals(listOf("a", "b"), first.shown)
        assertEquals(listOf("a"), FolderPrefsChange(init = listOf("z")).applyTo(prefs(listOf("a"))).shown)
    }

    @Test
    fun `hide, show and pin are offered only when the PC keeps the choice`() {
        assertFalse(FolderPrefsState().editable)
        // Not read yet on an agent that keeps the choice: wait (no flash of every folder); unread or failed otherwise: show all.
        assertTrue(FolderPrefsState().pending(hasFolderPrefs = true))
        assertFalse(FolderPrefsState().pending(hasFolderPrefs = false))
        assertFalse(FolderPrefsState(supported = true, failed = true).pending(hasFolderPrefs = true))
        assertFalse(FolderPrefsState(supported = true, prefs = prefs()).pending(hasFolderPrefs = true))
        assertFalse(FolderPrefsState(supported = true).editable)
        assertTrue(FolderPrefsState(supported = true, prefs = prefs()).editable)
    }
}
