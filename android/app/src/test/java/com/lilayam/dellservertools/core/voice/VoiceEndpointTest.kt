package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Hands-free, an utterance ends [VoiceController.ENDPOINT_MS] after the last new words, even if the recognizer doesn't. */
class VoiceEndpointTest {
    private class ManualIn : SpeechIn {
        var listener: SpeechIn.Listener? = null
        var cancels = 0
        override fun start(listener: SpeechIn.Listener) { this.listener = listener }
        override fun finish() {}
        override fun cancel() { cancels++ }
    }

    private lateinit var input: ManualIn
    private lateinit var chat: VoiceControllerTest.RecordingChat
    private lateinit var voice: VoiceController
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()

    @BeforeEach
    fun setUp() {
        input = ManualIn()
        chat = VoiceControllerTest.RecordingChat()
        val speech = ScriptedSpeech(async = false, autoFinish = true)
        voice = VoiceController(input, speech.output, chat, endpointTimer = { ms, block -> timers += ms to block })
    }

    @Test
    fun `quiet after the last words sends what is on screen and stops the recognizer`() {
        voice.input(VoiceInput.MicTapped)
        input.listener!!.onPartial("big")
        input.listener!!.onPartial("big benefits")
        assertEquals(VoiceController.ENDPOINT_MS, timers.last().first)
        val cancels = input.cancels
        timers.last().second()
        assertEquals(listOf("big benefits"), chat.sent)
        assertEquals(cancels + 1, input.cancels)
    }

    @Test
    fun `new words restart the wait`() {
        voice.input(VoiceInput.MicTapped)
        input.listener!!.onPartial("big")
        val first = timers.last().second
        input.listener!!.onPartial("big benefits for")
        first()
        assertTrue(chat.sent.isEmpty())
        timers.last().second()
        assertEquals(listOf("big benefits for"), chat.sent)
    }

    @Test
    fun `the recognizer's own final result first, the wait ending later sends nothing more`() {
        voice.input(VoiceInput.MicTapped)
        val l = input.listener!!
        l.onPartial("hello")
        val pending = timers.last().second
        l.onFinal("hello there")
        pending()
        assertEquals(listOf("hello there"), chat.sent)
    }

    @Test
    fun `no wait while the mic is held`() {
        voice.input(VoiceInput.MicPressed)
        input.listener!!.onPartial("part one")
        assertTrue(timers.isEmpty())
    }

    @Test
    fun `nothing on screen, no wait`() {
        voice.input(VoiceInput.MicTapped)
        input.listener!!.onPartial("")
        assertTrue(timers.isEmpty())
    }
}
