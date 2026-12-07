package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatSync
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Speak mode's background loop against the real agent (fake_claude.py "background"): the phone says "One sec.", speaks
 * the immediate reply, answers another message while the helper runs, then speaks the result of the turn Claude
 * starts by itself (`turn_end` with `woke`).
 */
class ClaudeVoiceBackgroundContractTest {
    // Long enough to ask something else while the helper runs.
    private val agent = RealAgent(env = mapOf("FAKE_CLAUDE_BG_SECONDS" to "4"))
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
    fun `voice send, One sec, the immediate reply, an answer while the helper works, then the woke result`() {
        val c = agent.client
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
            speech.input.say("run the tests in the background")
            voice.input(VoiceInput.MicReleased)
            waitFor("the immediate reply") { speech.output.spoken.isNotEmpty() }
            assertEquals("One sec.", speech.output.statuses.firstOrNull())
            assertEquals(listOf("I started the tests in the background."), speech.output.spoken)

            // The helper is still running: this is answered at once, not after it.
            voice.input(VoiceInput.MicPressed)
            speech.input.say("hello")
            voice.input(VoiceInput.MicReleased)
            waitFor("the answer while the helper works") { speech.output.spoken.size >= 2 }
            assertEquals("Yes, I can hear you.", speech.output.spoken[1])
            val events = c.events(id, 0, 0).events
            assertTrue(events.none { it is ChatEvent.TurnEnd && it.woke }, "the helper finished too early: $events")

            waitFor("the woke result") { speech.output.spoken.size >= 3 }
            assertEquals("By the way, The tests finished: all pass.", speech.output.spoken[2])
            assertEquals(3, speech.output.spoken.size)
            val all = c.events(id, 0, 0).events
            assertEquals(1, all.count { it is ChatEvent.TurnEnd && it.woke })
            assertEquals(listOf("run the tests in the background" to true, "hello" to true), agent.claudeHeard())
            assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
        } finally {
            voice.close()
            sync.stop()
            speech.close()
        }
    }
}
