package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatItem
import com.lilayam.dellservertools.core.claude.ChatSync
import com.lilayam.dellservertools.core.claude.ChatTimeline
import com.lilayam.dellservertools.core.claude.chatApi
import com.lilayam.dellservertools.core.voice.VoiceChat
import com.lilayam.dellservertools.core.voice.VoiceController
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.testing.ScriptedSpeech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The agent compacting a long chat (feature `auto_compact`) against the real agent: the conversation is past the
 * threshold after the first turn (fake_claude.py starts it at 6000 tokens), the agent compacts while idle, the chat
 * shows one "Summarized" line, and speak mode neither says anything for it nor loses track of the next reply.
 */
class ClaudeCompactContractTest {
    private val agent = RealAgent(env = mapOf("CHAT_COMPACT_TOKENS" to "5000", "CHAT_COMPACT_IDLE_SECONDS" to "0",
        "FAKE_CLAUDE_BASE_TOKENS" to "6000"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class MemoryCache : ChatCache {
        override fun load(key: String): CachedChat? = null
        override fun save(key: String, chat: CachedChat) {}
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        agent.close()
    }

    private fun waitFor(what: String, ms: Long = 20_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(25)
        }
    }

    @Test
    fun `a compaction shows one line, says nothing aloud, and the next voice message still gets its reply`() {
        val c = agent.client
        assertTrue("auto_compact" in c.info().features)
        val id = c.startChat("myproject").id
        val sync = ChatSync(c.chatApi(), id, MemoryCache(), waitSeconds = 5)
        val speech = ScriptedSpeech()
        val voice = VoiceController(speech.input, speech.output, object : VoiceChat {
            override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
            override fun interrupt() = c.interrupt(id)
            override fun answer(id: String, allow: Boolean) = c.answerPermission(sync.chatId, id, allow)
        })
        sync.onEvents = voice::onEvents
        sync.start(scope)
        try {
            voice.input(VoiceInput.MicPressed)
            speech.input.say("hello")
            voice.input(VoiceInput.MicReleased)
            waitFor("the first reply") { speech.output.spoken.isNotEmpty() }
            waitFor("the compaction") {
                c.events(id, 0, 0).events.any { it is ChatEvent.Compacted && it.state == "done" }
            }

            voice.input(VoiceInput.MicPressed)
            speech.input.say("are you still there")
            voice.input(VoiceInput.MicReleased)
            waitFor("the second reply") { speech.output.spoken.size >= 2 }
            assertEquals(listOf("Yes, I can hear you.", "Yes, I can hear you."), speech.output.spoken)

            val all = c.events(id, 0, 0).events
            val view = ChatTimeline.build(all, null, emptyList())
            assertEquals(listOf("Summarized to stay fast (7k → 1k)"),
                view.items.filterIsInstance<ChatItem.Compacted>().map { it.text })
            assertFalse(view.busy)
            assertEquals(2, all.count { it is ChatEvent.TurnEnd })
            val heard = agent.claudeHeard()
            assertEquals(listOf("hello" to true, "are you still there" to true), heard.filter { !it.first.startsWith("/") })
            assertTrue(heard.single { it.first.startsWith("/") }.first.startsWith("/compact "), heard.toString())
            Thread.sleep(300)
            assertEquals(2, speech.output.spoken.size)
        } finally {
            voice.close()
            sync.stop()
            speech.close()
        }
    }
}
