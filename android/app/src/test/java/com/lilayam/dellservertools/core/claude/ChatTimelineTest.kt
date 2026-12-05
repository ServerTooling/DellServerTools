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
        // 500 chars, one sentence: under the spoken cap, so spoken whole.
        val words = "word ".repeat(100).trim()
        assertEquals(words, SpokenText.forSpeech(listOf("<spoken>$words</spoken>")))
    }

    @Test
    fun `a two-sentence spoken part of about 420 chars is spoken whole`() {
        val first = "I moved the build cache onto the faster disk and reran the whole suite, which now finishes " +
            "in about four minutes instead of eleven, and nothing else in the pipeline needed to change for that."
        val second = "The one failure left is the flaky upload test, which times out on the slow mirror; I would " +
            "like to retry it twice on the other mirror before we treat it as a real bug, so tell me if that " +
            "plan is alright with you."
        val spoken = "$first $second"
        assertTrue(spoken.length in 400..450, "length ${spoken.length}")
        assertEquals(spoken, SpokenText.forSpeech(listOf("<spoken>$spoken</spoken> Details follow.")))
    }

    @Test
    fun `an over-cap spoken part is cut at a sentence end, without an ellipsis`() {
        val sentence = "This sentence is padding to push the spoken part well past its safety cap of characters. "
        val spoken = sentence.repeat(15).trim()
        assertTrue(spoken.length > SpokenText.MAX_SPOKEN_CHARS)
        val said = SpokenText.forSpeech(listOf("<spoken>$spoken</spoken>"))
        assertTrue(said.length <= SpokenText.MAX_SPOKEN_CHARS, "length ${said.length}")
        assertTrue(said.endsWith("characters."), said)
        assertFalse(said.endsWith("…"), said)
        assertTrue(spoken.startsWith(said))
    }

    @Test
    fun `a single giant spoken sentence still gets a word cut with an ellipsis`() {
        val said = SpokenText.forSpeech(listOf("<spoken>" + "word ".repeat(300) + "</spoken>"))
        assertTrue(said.length <= SpokenText.MAX_SPOKEN_CHARS + 1 && said.endsWith("word…"), said)
    }

    @Test
    fun `the untagged fallback stays capped at the short limit`() {
        val said = SpokenText.forSpeech(listOf("word ".repeat(100)))
        assertTrue(said.length <= SpokenText.MAX_CHARS + 1 && said.endsWith("…"), said)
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

    @Test
    fun `a turn Claude starts by itself shows its reply but closes none of the user's messages`() {
        val woke = ChatEvent.TurnEnd(++seq, 0.0, true, false, null, woke = true)
        val v = ChatTimeline.build(listOf(user("a1b2c3d4", "run the tests"), said("Started them in the background."),
            end(), user("b2c3d4e5", "and the docs?"), said("The tests pass."), woke), null, emptyList())
        assertTrue(v.busy)  // "and the docs?" is still waiting for its own reply
        assertEquals("The tests pass.", (v.items.last() as ChatItem.Reply).text)
    }

    @Test
    fun `a finished compaction is one muted line between turns and leaves the turn count alone`() {
        val events = listOf(user("a1b2c3d4", "hello"), said("Hi."), end(),
            ClaudeChatJson.event(org.json.JSONObject(
                """{"seq": ${++seq}, "t": 1, "type": "compact", "state": "running", "before": 181400}""")),
            ClaudeChatJson.event(org.json.JSONObject(
                """{"seq": ${++seq}, "t": 2, "type": "compact", "state": "done", "before": 181400, "after": 21600}""")),
            user("b2c3d4e5", "and now?"), said("Still here."), end())
        val v = ChatTimeline.build(events, null, emptyList())
        val lines = v.items.filterIsInstance<ChatItem.Compacted>()
        assertEquals(listOf("Summarized to stay fast (181k → 22k)"), lines.map { it.text })
        assertEquals(ChatItem.Reply::class, v.items[v.items.indexOf(lines[0]) - 1]::class)
        assertFalse(v.busy)
        // A failed one shows nothing; without numbers the line still reads.
        val failed = ClaudeChatJson.event(org.json.JSONObject(
            """{"seq": ${++seq}, "t": 3, "type": "compact", "state": "failed", "before": 70000, "error": "no"}"""))
        assertTrue(ChatTimeline.build(listOf(failed), null, emptyList()).items.isEmpty())
        assertEquals("Summarized to stay fast", ChatItem.Compacted("c1", 0, 0).text)
        assertEquals("Summarized to stay fast (65k → 900)", ChatItem.Compacted("c1", 65_000, 900).text)
    }

    @Test
    fun `compact events survive the phone's cache`() {
        val e = ChatEvent.Compacted(7, 1.5, "done", 180_000, 22_000)
        assertEquals(e, ClaudeChatJson.event(ClaudeChatJson.toJson(e)))
    }

    @Test
    fun `woke is read from the turn_end event`() {
        val e = ClaudeChatJson.event(org.json.JSONObject(
            """{"seq": 3, "t": 1, "type": "turn_end", "ok": true, "interrupted": false, "woke": true}"""))
        assertTrue((e as ChatEvent.TurnEnd).woke)
        val plain = ClaudeChatJson.event(org.json.JSONObject("""{"seq": 4, "t": 1, "type": "turn_end", "ok": true}"""))
        assertFalse((plain as ChatEvent.TurnEnd).woke)
    }

    @Test
    fun `a reply carries its reaction, and an answer reaction is a small line that still opens a turn`() {
        val q = said("Should I deploy?")
        val events = listOf(
            user("a1b2c3d4", "check it"), q, end(),
            ChatEvent.Reaction(++seq, 0.0, q.seq, "❤️", false),
            ChatEvent.Reaction(++seq, 0.0, q.seq, "👍", true),
            ChatEvent.User(++seq, 0.0, "reaction-1", "[Reaction] 👍 on your message: \"Should I deploy?\"", false,
                emptyList(), emoji = "👍", target = q.seq),
        )
        val v = ChatTimeline.build(events, null, emptyList())
        val reply = v.items.filterIsInstance<ChatItem.Reply>().single()
        assertEquals(q.seq, reply.seq)
        assertEquals("👍", reply.reaction)
        val line = v.items.last() as ChatItem.Reacted
        assertEquals("👍 reacted", line.text)
        assertTrue(v.items.none { it is ChatItem.Message && it.text.startsWith("[Reaction]") })
        assertTrue(v.busy, "the answer reaction is a turn")

        val removed = ChatTimeline.build(events.take(4) + ChatEvent.Reaction(++seq, 0.0, q.seq, null, false), null, emptyList())
        assertNull(removed.items.filterIsInstance<ChatItem.Reply>().single().reaction)
    }

    @Test
    fun `a reply of several blocks reacts on its last block, or the one already holding the reaction`() {
        val first = said("Part one.")
        val second = said("Shall I go on?")
        val base = listOf(user("a1b2c3d4", "go"), first, second, end())
        val plain = ChatTimeline.build(base, null, emptyList()).items.filterIsInstance<ChatItem.Reply>().single()
        assertEquals(second.seq, plain.seq)
        assertNull(plain.reaction)
        val onFirst = ChatTimeline.build(base + ChatEvent.Reaction(++seq, 0.0, first.seq, "✅", false), null, emptyList())
            .items.filterIsInstance<ChatItem.Reply>().single()
        assertEquals(first.seq to "✅", onFirst.seq to onFirst.reaction)
        // The reply being typed can't take a reaction yet.
        assertNull((ChatTimeline.build(emptyList(), ChatPartial(1, "typing"), emptyList()).items.single() as ChatItem.Reply).seq)
    }

    @Test
    fun `messages and replies carry their time, woke replies too, and it survives the phone's cache`() {
        val events = listOf(
            ChatEvent.User(1, 1_700_000_000.25, "a1b2c3d4", "run the tests", false, emptyList()),
            ChatEvent.Assistant(2, 1_700_000_005.0, "Running them."),
            ChatEvent.Assistant(3, 1_700_000_009.5, "They pass."),
            ChatEvent.TurnEnd(4, 1_700_000_010.0, true, false, null),
            // A helper finished and woke Claude: a reply with no message of ours before it.
            ChatEvent.Assistant(5, 1_700_000_100.0, "The helper is done."),
            ChatEvent.TurnEnd(6, 1_700_000_101.0, true, false, null, woke = true),
        )
        val cached = CachedChat.fromJson(CachedChat(events.map { ClaudeChatJson.event(ClaudeChatJson.toJson(it)) },
            emptyList()).toJson())!!.events
        val items = ChatTimeline.build(cached, ChatPartial(1, "typing"),
            listOf(OutgoingMessage("mmmmmmmm", "later", false, emptyList()))).items
        assertEquals(1_700_000_000.25, (items[0] as ChatItem.Message).time)
        assertEquals(1_700_000_009.5, (items[1] as ChatItem.Reply).time)  // its last block's
        assertEquals(1_700_000_100.0, (items[2] as ChatItem.Reply).time)
        // Still being typed or sent: no time yet.
        assertEquals(0.0, (items[3] as ChatItem.Reply).time)
        assertEquals(0.0, (items[4] as ChatItem.Message).time)
    }
}
