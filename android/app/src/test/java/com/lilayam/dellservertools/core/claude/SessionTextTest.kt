package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SessionTextTest {
    private val now = 1_700_000_000L
    private fun ago(d: Long) = SessionText.ago(now - d, now) { "date $it" }

    @Test
    fun `how long ago reads like the Claude app`() {
        assertEquals("just now", ago(5))
        assertEquals("just now", ago(-30))  // the PC's clock a little ahead
        assertEquals("4 min ago", ago(4 * 60 + 59))
        assertEquals("3 h ago", ago(3 * 3600))
        assertEquals("yesterday", ago(30 * 3600))
        assertEquals("4 days ago", ago(4 * 86_400))
        assertEquals("date ${now - 8 * 86_400}", ago(8 * 86_400))
        assertEquals("", SessionText.ago(0, now) { "x" })
    }

    @Test
    fun `untitled sessions say what they are`() {
        val s = ClaudeSession("u", "", 0, false, null, false, false)
        assertEquals("Untitled conversation", SessionText.title(s))
        assertEquals("New session", SessionText.title(s.copy(chat = "c")))
        assertEquals("Fix it", SessionText.title(s.copy(title = "Fix it")))
    }

    @Test
    fun `sessions parse, a null chat is no chat`() {
        val list = ClaudeChatJson.sessions(JSONObject("""{"sessions": [
            {"session": "a", "title": "One", "updated": 5, "archived": false, "chat": "0123456789abcdef", "running": true, "busy": true},
            {"session": "b", "title": "", "updated": 4, "archived": true, "chat": null, "running": false, "busy": false}]}"""))
        assertEquals(ClaudeSession("a", "One", 5, false, "0123456789abcdef", true, true), list[0])
        assertNull(list[1].chat)
        assertTrue(list[1].archived)
        assertFalse(list[1].running)
    }

    @Test
    fun `the sessions feature`() {
        val info = ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.4.0", "apiVersion": 1, "hostname": "mypc",
            "defaults": {}, "features": ["chat", "permission_mode", "sessions"]}"""))
        assertTrue(info.hasSessions)
        assertFalse(info.copy(features = setOf("chat")).hasSessions)
    }
}
