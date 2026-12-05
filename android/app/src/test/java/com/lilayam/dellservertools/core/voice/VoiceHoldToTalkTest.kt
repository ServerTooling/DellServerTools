package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Hold to talk: pauses of any length while the mic is held never send; only the release does. */
class VoiceHoldToTalkTest {
    private val m = VoiceStateMachine()

    @Test
    fun `a pause while held keeps the words and listens on, the release sends all of it`() {
        m.on(VoiceInput.MicPressed)
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.Heard("part one", final = true)))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.Heard("part two", final = true)))
        assertEquals("part one part two", m.state.heard)
        assertEquals(listOf(VoiceEffect.FinishListening), m.on(VoiceInput.MicReleased))
        val fx = m.on(VoiceInput.HeardNothing)  // the last run heard nothing more
        assertEquals(listOf(VoiceEffect.Send("part one part two"), VoiceEffect.Status(VoiceStateMachine.SAY_HEARD)), fx)
        assertEquals(VoicePhase.THINKING, m.state.phase)
        assertEquals("", m.state.heldText)
    }

    @Test
    fun `the words said up to the release come after the ones before the pause`() {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.Heard("part one", final = true))
        m.on(VoiceInput.MicReleased)
        assertEquals(VoiceEffect.Send("part one part two"), m.on(VoiceInput.Heard("part two", final = true)).first())
    }

    @Test
    fun `the live transcript shows everything heard while held, not just the current piece`() {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.Heard("big", final = false))
        assertEquals("big", m.state.heard)
        m.on(VoiceInput.Heard("big benefits", final = true))
        m.on(VoiceInput.Heard("for", final = false))
        assertEquals("big benefits for", m.state.heard)
    }

    @Test
    fun `silence while held restarts the recognizer and sends nothing`() {
        m.on(VoiceInput.MicPressed)
        repeat(5) {
            assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.HeardNothing))
            assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.Heard("", final = true)))
        }
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertTrue(m.state.held)
    }

    @Test
    fun `released with nothing heard sends nothing`() {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.HeardNothing)
        m.on(VoiceInput.MicReleased)
        assertTrue(m.on(VoiceInput.HeardNothing).isEmpty())
        assertEquals(VoicePhase.IDLE, m.state.phase)
    }

    @Test
    fun `a real error while held shows and doesn't loop`() {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.Heard("part one", final = true))
        assertTrue(m.on(VoiceInput.ListenFailed("Speech recognition needs a connection.")).isEmpty())
        assertEquals("Speech recognition needs a connection.", m.state.error)
        assertEquals(VoicePhase.IDLE, m.state.phase)
        assertFalse(m.state.held)
    }

    @Test
    fun `a busy recognizer while held is retried a few times, then shows as an error`() {
        m.on(VoiceInput.MicPressed)
        repeat(VoiceStateMachine.HELD_BUSY_RETRIES) {
            assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.ListenBusy))
        }
        assertTrue(m.on(VoiceInput.ListenBusy).isEmpty())
        assertEquals(VoiceStateMachine.SAY_BUSY, m.state.error)
        assertEquals(VoicePhase.IDLE, m.state.phase)
    }

    @Test
    fun `words heard reset the busy count`() {
        m.on(VoiceInput.MicPressed)
        repeat(VoiceStateMachine.HELD_BUSY_RETRIES) { m.on(VoiceInput.ListenBusy) }
        m.on(VoiceInput.Heard("hello", final = true))
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.ListenBusy))
    }

    @Test
    fun `a busy recognizer without the mic held is nothing heard, as before`() {
        m.on(VoiceInput.MicTapped)
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.ListenBusy))  // open mic: listens again
        assertEquals(VoicePhase.LISTENING, m.state.phase)
    }

    @Test
    fun `hands-free still sends after a pause`() {
        m.on(VoiceInput.MicTapped)
        assertFalse(m.state.held)
        assertEquals(VoiceEffect.Send("part one"), m.on(VoiceInput.Heard("part one", final = true)).first())
    }

    @Test
    fun `end to end, a held mic with a pause sends one message on release`() {
        val speech = ScriptedSpeech(async = false, autoFinish = false)
        val chat = VoiceControllerTest.RecordingChat()
        val voice = VoiceController(speech.input, speech.output, chat)
        voice.input(VoiceInput.MicPressed)
        speech.input.say("part one")  // the recognizer ends on the pause
        assertTrue(speech.input.listening, "listening stopped while the mic is held")
        speech.input.silence()
        assertTrue(speech.input.listening)
        speech.input.say("part two")
        assertTrue(chat.sent.isEmpty())
        assertEquals("part one part two", voice.state.value.heard)
        voice.input(VoiceInput.MicReleased)
        assertEquals(listOf("part one part two"), chat.sent)
        assertEquals(4, speech.input.starts)
    }
}
