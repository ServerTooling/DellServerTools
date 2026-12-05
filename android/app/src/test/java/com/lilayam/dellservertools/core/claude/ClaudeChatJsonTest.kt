package com.lilayam.dellservertools.core.claude

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The chat JSON of linux-agent/API.md "In-app chats". */
class ClaudeChatJsonTest {
    private val page = JSONObject("""
        {"events": [
          {"seq": 1, "t": 1700000000.5, "type": "user", "id": "abcdefgh", "text": "Hi, hello, can you hear me?",
           "voice": true, "files": [{"fileId": "0123456789abcdef0123456789abcdef", "name": "a.png", "size": 3, "mime": "image/png"}]},
          {"seq": 2, "t": 1700000001, "type": "status", "state": "ready"},
          {"seq": 3, "t": 1700000002, "type": "tool", "id": "t1", "name": "Bash", "summary": "Bash: npm test"},
          {"seq": 4, "t": 1700000003, "type": "tool_done", "id": "t1", "error": true},
          {"seq": 5, "t": 1700000004, "type": "permission", "id": "0123456789abcdef", "tool": "Bash", "summary": "Bash: rm x", "detail": "rm x"},
          {"seq": 6, "t": 1700000005, "type": "permission_answer", "id": "0123456789abcdef", "allow": false, "auto": true},
          {"seq": 7, "t": 1700000006, "type": "file", "fileId": "f", "name": "r.txt", "size": 9, "mime": "", "caption": "Report"},
          {"seq": 8, "t": 1700000007, "type": "assistant", "text": "<spoken>Yes.</spoken> Details."},
          {"seq": 9, "t": 1700000008, "type": "turn_end", "ok": false, "interrupted": false, "error": "crashed"},
          {"seq": 10, "t": 1700000009, "type": "something_new", "x": 1},
          {"seq": 11, "t": 1700000010, "type": "mode", "mode": "acceptEdits"},
          {"seq": 12, "t": 1700000011, "type": "mode", "mode": "default", "requested": "auto"},
          {"seq": 13, "t": 1700000012, "type": "reaction", "target": 8, "emoji": "👍", "answer": true},
          {"seq": 14, "t": 1700000013, "type": "user", "id": "reaction-0123456789abcdef", "text": "[Reaction] 👍 on your message: \"Yes. Details.\"",
           "voice": false, "files": [], "reaction": true, "emoji": "👍", "target": 8},
          {"seq": 15, "t": 1700000014, "type": "reaction", "target": 8, "emoji": null, "answer": false}
        ], "last": 15, "more": true, "partial": {"n": 2, "text": "typing"},
        "chat": {"id": "0123456789abcdef", "folder": "myproject", "title": "Hi", "created": 1, "updated": 2,
                 "continued": true, "permissionMode": "default", "running": true, "busy": false}}
    """)

    @Test
    fun `every event type parses`() {
        val p = ClaudeChatJson.events(page)
        assertEquals(15, p.events.size)
        val u = p.events[0] as ChatEvent.User
        assertEquals("Hi, hello, can you hear me?", u.text)
        assertTrue(u.voice)
        assertTrue(u.files.single().isImage)
        assertEquals(ChatEvent.Status(2, 1700000001.0, "ready"), p.events[1])
        assertEquals(true, (p.events[3] as ChatEvent.ToolDone).error)
        assertEquals(true, (p.events[5] as ChatEvent.PermissionAnswer).auto)
        assertEquals("application/octet-stream", (p.events[6] as ChatEvent.FileShared).file.mime)
        assertEquals("crashed", (p.events[8] as ChatEvent.TurnEnd).error)
        assertEquals(ChatEvent.Unknown(10, 1700000009.0, "something_new"), p.events[9])
        assertEquals(ChatEvent.ModeChanged(11, 1700000010.0, "acceptEdits", null), p.events[10])
        assertEquals(ChatEvent.ModeChanged(12, 1700000011.0, "default", "auto"), p.events[11])
        assertEquals(ChatEvent.Reaction(13, 1700000012.0, 8, "👍", true), p.events[12])
        val reacted = p.events[13] as ChatEvent.User
        assertEquals(Triple(true, "👍", 8L), Triple(reacted.reaction, reacted.emoji, reacted.target))
        assertEquals(false, u.reaction)
        assertNull((p.events[14] as ChatEvent.Reaction).emoji)
        assertEquals(PermissionMode.MANUAL, p.chat?.permissionMode)
        assertEquals(ChatPartial(2, "typing"), p.partial)
        assertTrue(p.more)
        assertEquals("myproject", p.chat?.folder)
        assertTrue(p.chat!!.continued)
    }

    @Test
    fun `events survive the phone's cache unchanged`() {
        val p = ClaudeChatJson.events(page)
        for (e in p.events) assertEquals(e, ClaudeChatJson.event(ClaudeChatJson.toJson(e)))
        val cached = CachedChat(p.events, listOf(OutgoingMessage("mmmmmmmm", "later", true,
            listOf(ChatFile("f", "a.png", 3, "image/png")), failed = true)))
        assertEquals(cached, CachedChat.fromJson(cached.toJson()))
        assertNull(CachedChat.fromJson("not json"))
        assertNull(CachedChat.fromJson(null))
    }

    @Test
    fun `no partial and an upload in progress`() {
        val p = ClaudeChatJson.events(JSONObject("""{"events": [], "last": 0, "more": false, "partial": null}"""))
        assertNull(p.partial)
        assertNull(p.chat)
        assertEquals(UploadProgress(1048576, false, null), ClaudeChatJson.upload(JSONObject("""{"received": 1048576, "done": false}""")))
        val done = ClaudeChatJson.upload(JSONObject("""{"received": 3, "done": true, "file": {"fileId": "x", "name": "a", "size": 3, "mime": "text/plain"}}"""))
        assertEquals("x", done.file?.fileId)
    }

    @Test
    fun `folder mode and chat features`() {
        val f = ClaudeHostJson.folder(JSONObject("""{"name": "a", "path": "/p", "health": "down", "mode": "app", "trusted": true}"""))
        assertEquals(ClaudeMode.IN_APP, f.mode)
        assertTrue(f.trusted)
        assertEquals(ClaudeMode.REMOTE_CONTROL, ClaudeHostJson.folder(JSONObject("""{"name": "b", "path": "/p", "health": "ok"}""")).mode)
        val info = ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.2.0", "apiVersion": 1, "features": ["chat"],
            "capabilities": {"ffmpeg": true, "whisper": false}}"""))
        assertTrue(info.hasChat)
        assertTrue(info.ffmpeg)
        assertEquals(false, ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.1.0", "apiVersion": 1}""")).hasChat)
        assertEquals(false, info.hasPermissionMode)
        assertTrue(ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.3.0", "apiVersion": 1,
            "features": ["chat", "permission_mode"]}""")).hasPermissionMode)
        assertEquals(false, info.hasReactions)
        assertTrue(ClaudeHostJson.info(JSONObject("""{"agentVersion": "1.6.0", "apiVersion": 1,
            "features": ["chat", "reactions"]}""")).hasReactions)
        assertEquals(listOf("👍", "❤️", "✅", "😂", "🙏", "🚀", "👎"), Reactions.ALL)
    }

    @Test
    fun `permission modes are the Claude app's four, and nothing else is read`() {
        assertEquals(listOf("default", "acceptEdits", "plan", "auto"), PermissionMode.entries.map { it.wire })
        assertEquals(listOf("Manual", "Accept edits", "Plan", "Auto"), PermissionMode.entries.map { it.label })
        for (bad in listOf("bypassPermissions", "dontAsk", "manual", "", null)) assertNull(PermissionMode.fromWire(bad))
        val older = ClaudeChatJson.chat(JSONObject("""{"id": "c", "folder": "f", "title": "", "created": 1, "updated": 1}"""))
        assertNull(older.permissionMode, "an agent before 1.3.0 has no mode")
    }
}
