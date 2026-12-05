package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A final result that rewrites the words the user saw never replaces them. */
class TranscriptTest {
    @Test
    fun `a final that agrees with the partial wins, corrections and the last words included`() {
        assertEquals("Hello, can you hear me?", Transcript.pick("hello can you", listOf("Hello, can you hear me?")))
        assertEquals("big benefit", Transcript.pick("big benefits", listOf("big benefit")))
        assertEquals("big benefits", Transcript.pick("big", listOf("big benefits")))
    }

    @Test
    fun `a final that replaces the sentence loses to what the user saw`() {
        assertEquals("big benefits", Transcript.pick("big benefits", listOf("pictures")))
        assertEquals("run the tests", Transcript.pick("run the tests", listOf("Claude")))
    }

    @Test
    fun `an alternative that agrees is taken over a first one that doesn't`() {
        assertEquals("big benefits", Transcript.pick("big benefit", listOf("pictures", "big benefits")))
    }

    @Test
    fun `no partial takes the final, no final takes the partial`() {
        assertEquals("pictures", Transcript.pick("", listOf("pictures")))
        assertEquals("big benefits", Transcript.pick("big benefits", emptyList()))
        assertEquals("big benefits", Transcript.pick("big benefits", listOf("  ")))
        assertEquals("", Transcript.pick("", emptyList()))
    }

    @Test
    fun `the controller sends the partial when the final rewrites it`() {
        var current: SpeechIn.Listener? = null
        val input = object : SpeechIn {
            override fun start(listener: SpeechIn.Listener) { current = listener }
            override fun finish() {}
            override fun cancel() {}
        }
        val chat = VoiceControllerTest.RecordingChat()
        val voice = VoiceController(input, ScriptedSpeech(async = false).output, chat)
        voice.input(VoiceInput.MicTapped)
        current!!.onPartial("big")
        current!!.onPartial("big benefits")
        current!!.onFinal("pictures")
        assertEquals(listOf("big benefits"), chat.sent)
    }
}
