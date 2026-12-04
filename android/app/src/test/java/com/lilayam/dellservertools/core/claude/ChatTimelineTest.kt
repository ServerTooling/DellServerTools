package com.lilayam.dellservertools.core.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatTimelineTest {
    private var seq = 0L
    private fun user(id: String, text: String, voice: Boolean = false) = ChatEvent.User(++seq, 0.0, id, text, voice, emptyList())
    private fun said(text: String) = ChatEvent.Assistant(++seq, 0.0, text)
    private fun end(ok: Boolean = true, interrupted: Boolean = false) = ChatEvent.TurnEnd(++seq, 0.0, ok, interrupted, null)

    @Test
    fun `spoken text is the tagged part, collapsed and capped`() {
        assertEquals("Yes, I can hear you.", SpokenText.extract("<spoken>Yes, I can\n hear you.</spoken> You said: hi"))
        assertNull(SpokenText.extract("no tags"))
        assertNull(SpokenText.extract("<spoken> </spoken>"))
        assertEquals("You said: hi", SpokenText.details("<spoken>Yes.</spoken> You said: hi"))
        assertEquals("Yes. You said: hi", SpokenText.display("<spoken>Yes.</spoken> You said: hi"))
        val long = SpokenText.forSpeech(listOf("<spoken>" + "word ".repeat(100) + "</spoken>"))
        assertTrue(long.length <= SpokenText.MAX_CHARS + 1 && long.endsWith("…"), long)
    }

    @Test
    fun `without tags the first two sentences are spoken as plain words`() {
        assertEquals("Fixed it. Tests pass.", SpokenText.forSpeech(listOf("Fixed it. Tests pass. Details follow.")))
        assertEquals("Run npm test.", SpokenText.forSpeech(listOf("# Run `npm test`.\n```\ncode\n```")))
        assertEquals("", SpokenText.forSpeech(listOf("```\nonly code\n```")))
        // The first block with tags wins, even if a later block is the one with them.
        assertEquals("Second.", SpokenText.forSpeech(listOf("First block.", "<spoken>Second.</spoken>")))
    }

    @Test
    fun `a voice turn keeps what was said aloud`() {
        val v = ChatTimeline.build(listOf(user("a1b2c3d4", "can you hear me", voice = true),
            said("<spoken>Yes, I can hear you.</spoken> You said: can you hear me"), end()), null, emptyList())
        val reply = v.items[1] as ChatItem.Reply
        assertEquals("Yes, I can hear you.", reply.spoken)
        assertEquals("Yes, I can hear you. You said: can you hear me", reply.text)
        assertFalse(v.busy)
    }

    @Test
    fun `a typed turn has no spoken part`() {
        val v = ChatTimeline.build(listOf(user("a1b2c3d4", "hi"), said("Hello."), end()), null, emptyList())
        assertNull((v.items[1] as ChatItem.Reply).spoken)
    }

    @Test
    fun `tools group into one line and permissions show their answer`() {
        val v = ChatTimeline.build(listOf(user("a1b2c3d4", "go"),
            ChatEvent.Tool(++seq, 0.0, "t1", "Bash", "Bash: ls"), ChatEvent.ToolDone(++seq, 0.0, "t1", false),
            ChatEvent.Tool(++seq, 0.0, "t2", "Read", "Read: a"), ChatEvent.Tool(++seq, 0.0, "t3", "Bash", "Bash: b"),
            ChatEvent.Permission(++seq, 0.0, "p1", "Bash", "Bash: rm", "rm x")), null, emptyList())
        val tools = v.items[1] as ChatItem.Tools
        assertEquals("Ran 2 commands · Read 1 file", tools.summary)
        assertTrue(tools.running)
        assertEquals("p1", v.openPermission?.id)
        assertTrue(v.busy)
        val answered = ChatTimeline.build(listOf(ChatEvent.Permission(++seq, 0.0, "p2", "Bash", "s", "d"),
            ChatEvent.PermissionAnswer(++seq, 0.0, "p2", false, true)), null, emptyList())
        val p = answered.items[0] as ChatItem.Permission
        assertEquals(false, p.answer)
        assertTrue(p.auto)
        assertNull(answered.openPermission)
    }

    @Test
    fun `outgoing messages show until the PC confirms them, typing shows last`() {
        val out = listOf(OutgoingMessage("m1m1m1m1", "sent", false, emptyList()),
            OutgoingMessage("m2m2m2m2", "pending", true, emptyList()),
            OutgoingMessage("m3m3m3m3", "broken", false, emptyList(), failed = true))
        val v = ChatTimeline.build(listOf(user("m1m1m1m1", "sent")), ChatPartial(1, "Thinking about"), out)
        assertEquals(listOf("sent", "Thinking about", "pending", "broken"), v.items.map {
            when (it) { is ChatItem.Message -> it.text; is ChatItem.Reply -> it.text; else -> "?" }
        })
        assertTrue((v.items[2] as ChatItem.Message).pending)
        assertTrue((v.items[3] as ChatItem.Message).failed)
    }

    @Test
    fun `stopped and failed turns are marked`() {
        val v = ChatTimeline.build(listOf(user("a1b2c3d4", "go"), end(ok = false, interrupted = true)), null, emptyList())
        assertEquals(ChatItem.Ended("e2", true, null), v.items[1])
    }

    @Test
    fun `mode changes show as lines and the latest one is the chat's mode`() {
        val v = ChatTimeline.build(listOf(
            user("a1b2c3d4", "go"), end(),
            ChatEvent.ModeChanged(++seq, 0.0, "acceptEdits", null),
            ChatEvent.ModeChanged(++seq, 0.0, "default", "auto"),
            ChatEvent.ModeChanged(++seq, 0.0, "bypassPermissions", null),  // never shown, never taken as the mode
        ), null, emptyList())
        val lines = v.items.filterIsInstance<ChatItem.ModeChange>()
        assertEquals(listOf("Mode: Accept edits", "Auto isn't available here, so Claude is in Manual"), lines.map { it.text })
        assertEquals(PermissionMode.MANUAL, v.mode)
        assertNull(ChatTimeline.build(listOf(user("a1b2c3d4", "go")), null, emptyList()).mode)
    }
}
