package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The agent's JSON as linux-agent/API.md documents it. */
class ClaudeHostJsonTest {
    @Test
    fun `folders with each health`() {
        val f = ClaudeHostJson.folders(JSONObject("""
            {"folders": [
              {"name": "a", "path": "/home/me/repos/a", "health": "ok", "detail": "Connected · ~/repos/a",
               "autostart": true, "link": "https://claude.ai/code/session_1", "screen": "hi"},
              {"name": "b", "path": "/home/me/repos/b", "health": "waiting", "detail": "", "autostart": false,
               "link": null, "screen": "(y/n)?"},
              {"name": "c", "path": "/home/me/repos/c", "health": "something-new", "link": "javascript:alert(1)"}
            ], "user": "Me", "defaults": {"model": "claude-opus-5-5", "effort": "high"}}
        """.trimIndent()))
        assertEquals(listOf(ClaudeHealth.ONLINE, ClaudeHealth.INPUT_REQUIRED, ClaudeHealth.OFFLINE), f.folders.map { it.health })
        assertEquals("https://claude.ai/code/session_1", f.folders[0].link)
        assertTrue(f.folders[0].autostart)
        assertNull(f.folders[1].link)
        // Only claude.ai links are offered for opening.
        assertNull(f.folders[2].link)
        assertEquals(ClaudeDefaults("claude-opus-5-5", "high"), f.defaults)
        assertEquals("Me", f.user)
        assertEquals(listOf("Online", "Input req", "Offline"), f.folders.map { it.health.label })
    }

    @Test
    fun `a session link opens that conversation, the folder's environment link starts a new one`() {
        fun folder(link: String?) = ClaudeFolder("a", "/home/me/repos/a", ClaudeHealth.ONLINE, "", false, link, "")
        assertTrue(folder("https://claude.ai/code/session_01Example?from=cli").linkOpensSession)
        assertFalse(folder("https://claude.ai/code?environment=env_example").linkOpensSession)
        assertFalse(folder("https://claude.ai/code").linkOpensSession)
        assertFalse(folder(null).linkOpensSession)
    }

    @Test
    fun `info, action, update`() {
        val info = ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.0.0", "apiVersion": 1, "hostname": "mypc",
            "defaults": {"model": "Claude's default", "effort": "default"}, "user": null}"""))
        assertEquals(ClaudeHostInfo("1.0.0", 1, "mypc", ClaudeDefaults("Claude's default", "default"), null), info)

        val action = ClaudeHostJson.action(JSONObject("""{"code": 2, "output": "waiting",
            "status": {"name": "a", "health": "waiting", "autostart": false, "link": null, "screen": ""}}"""))
        assertEquals(2, action.code)
        assertEquals(ClaudeHealth.INPUT_REQUIRED, action.status.health)

        val check = ClaudeHostJson.updateCheck(JSONObject("""{"current": "1.0.0", "latest": null, "tag": null, "available": false}"""))
        assertEquals(ClaudeUpdateCheck("1.0.0", null, null, false), check)
        val done = ClaudeHostJson.updateResult(JSONObject("""{"from": "1.0.0", "to": "1.1.0", "updated": true, "output": "ok"}"""))
        assertTrue(done.updated)
        assertFalse(ClaudeHostJson.updateResult(JSONObject("{}")).updated)
    }

    @Test
    fun `error codes that need it get a plainer message`() {
        val outdated = ClaudeApiException(409, "runner_outdated", "whatever the agent said")
        assertEquals("This chat is still on older code and will update when Claude finishes the current task.",
            outdated.userMessage())
        // An agent from before runner_outdated passing its runner's bare reply on.
        assertEquals("This chat is still on older code on the PC. Reopen it to update it.",
            ClaudeApiException(400, "bad_request", "unknown op").userMessage())
        assertEquals("That chat is full.", ClaudeApiException(507, "chat_full", "That chat is full.").userMessage())
    }
}
