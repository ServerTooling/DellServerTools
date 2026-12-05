package com.lilayam.dellservertools.core.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Always-on listening in the state machine: talking while Claude works, and over Claude's voice. */
class VoiceBargeInMachineTest {
    private val m = VoiceStateMachine()

    /** Hands-free, "q" sent: Claude is working on it. */
    private fun working() {
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.Heard("q", final = true))
    }

    /** Hands-free, Claude is saying [text] in answer to "q". */
    private fun speaking(text: String = "A long answer.") {
        working()
        m.on(VoiceInput.ReplyReady(text))
        assertEquals(VoicePhase.SPEAKING, m.state.phase)
    }

    // ---------------------------------------------------------------- while Claude works

    @Test
    fun `hands-free, the mic keeps listening once a message is sent`() {
        m.on(VoiceInput.MicTapped)
        val fx = m.on(VoiceInput.Heard("q", final = true))
        assertEquals(listOf(VoiceEffect.Send("q"), VoiceEffect.Status(VoiceStateMachine.SAY_HEARD), VoiceEffect.ListenAlong), fx)
        assertEquals(VoicePhase.THINKING, m.state.phase)
        assertTrue(m.state.listeningAlong)
        assertEquals("q", m.state.heard)  // still on screen
    }

    @Test
    fun `speech while Claude works is sent at once as another message`() {
        working()
        m.on(VoiceInput.Heard("and", final = false))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertTrue(m.state.userTalking)
        val fx = m.on(VoiceInput.Heard("and also this", final = true))
        assertEquals(VoiceEffect.Send("and also this"), fx.first())
        assertTrue(VoiceEffect.ListenAlong in fx)
        assertEquals(2, m.state.awaiting)
        assertEquals(VoicePhase.THINKING, m.state.phase)
    }

    @Test
    fun `silence while Claude works just keeps listening`() {
        working()
        assertEquals(listOf(VoiceEffect.ListenAlong), m.on(VoiceInput.HeardNothing))
        assertEquals(listOf(VoiceEffect.ListenAlong), m.on(VoiceInput.Heard("", final = true)))
        assertTrue(m.on(VoiceInput.Heard("", final = false)).isEmpty())
        assertEquals(VoicePhase.THINKING, m.state.phase)
    }

    @Test
    fun `status lines are said while listening along, never while the user talks`() {
        working()
        assertEquals(listOf(VoiceEffect.Status("Still working.")), m.on(VoiceInput.StillWorking))
        m.on(VoiceInput.Heard("wait", final = false))
        assertTrue(m.on(VoiceInput.StillWorking).isEmpty())
    }

    @Test
    fun `a reply while the user talks over the background mic waits for them`() {
        working()
        m.on(VoiceInput.Heard("one more", final = false))
        assertTrue(m.on(VoiceInput.ReplyReady("Answer.")).isEmpty())
        val fx = m.on(VoiceInput.Heard("one more thing", final = true))
        assertEquals(listOf(VoiceEffect.Send("one more thing"), VoiceEffect.Speak("Answer.")), fx)
    }

    @Test
    fun `a reply closes the background mic before Claude talks`() {
        working()
        assertEquals(listOf(VoiceEffect.CancelListening, VoiceEffect.Speak("Answer.")), m.on(VoiceInput.ReplyReady("Answer.")))
        assertFalse(m.state.listeningAlong)
    }

    @Test
    fun `a question closes the background mic too`() {
        working()
        val fx = m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c1", "Bash", "Bash: ls")))
        assertEquals(VoiceEffect.CancelListening, fx.first())
        assertEquals(VoicePhase.NEEDS_OK, m.state.phase)
    }

    @Test
    fun `answering the question goes back to listening along`() {
        working()
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c2", "Bash", "Bash: ls")))
        val fx = m.on(VoiceInput.Yes)
        assertEquals(VoiceEffect.ListenAlong, fx.last())
        assertTrue(m.state.listeningAlong)
    }

    @Test
    fun `tapping the mic while Claude works closes and reopens the background mic`() {
        working()
        assertEquals(listOf(VoiceEffect.CancelListening), m.on(VoiceInput.MicTapped))
        assertEquals(MicMode.HOLD, m.state.mic)
        assertFalse(m.state.listeningAlong)
        assertEquals(listOf(VoiceEffect.ListenAlong), m.on(VoiceInput.MicTapped))
        assertEquals(MicMode.OPEN, m.state.mic)
    }

    @Test
    fun `hold to talk never listens along`() {
        m.on(VoiceInput.MicPressed)
        val fx = m.on(VoiceInput.Heard("q", final = true))
        assertFalse(VoiceEffect.ListenAlong in fx)
        assertFalse(m.state.listeningAlong)
    }

    @Test
    fun `a recognizer error while listening along stops retrying and shows`() {
        working()
        assertTrue(m.on(VoiceInput.ListenFailed("Speech recognition needs a connection.")).isEmpty())
        assertFalse(m.state.listeningAlong)
        assertEquals(MicMode.HOLD, m.state.mic)
        assertEquals("Speech recognition needs a connection.", m.state.error)
        assertTrue(m.on(VoiceInput.HeardNothing).isEmpty())
    }

    @Test
    fun `stop while listening along closes the mic and stops Claude`() {
        working()
        val fx = m.on(VoiceInput.StopWork)
        assertEquals(listOf(VoiceEffect.CancelListening, VoiceEffect.InterruptClaude), fx)
        assertFalse(m.state.listeningAlong)
    }

    @Test
    fun `the reply ending with nothing more to say keeps listening, now for a new message`() {
        working()
        m.on(VoiceInput.EarlyReply("Early."))
        m.on(VoiceInput.SpeechDone)
        assertTrue(m.state.listeningAlong)  // still working on the rest
        val fx = m.on(VoiceInput.ReplyReady("Early."))
        assertEquals(listOf(VoiceEffect.StartListening), fx)
        assertEquals(VoicePhase.LISTENING, m.state.phase)
    }

    // ---------------------------------------------------------------- over Claude's voice

    @Test
    fun `hands-free, Claude's voice can be talked over`() {
        speaking()
        assertTrue(m.state.hearsOverSpeech)
    }

    @Test
    fun `the user's voice stops Claude's at once and captures what they say`() {
        speaking()
        val fx = m.on(VoiceInput.BargeIn)
        assertEquals(listOf(VoiceEffect.StopSpeaking, VoiceEffect.CaptureBargeIn), fx)
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertTrue(m.state.userTalking)  // before any words arrive: nothing may cut them off
        assertEquals("A long answer.", m.state.said)  // the reply stays on screen
        val sent = m.on(VoiceInput.Heard("wait, do this instead", final = true))
        assertEquals(VoiceEffect.Send("wait, do this instead"), sent.first())
    }

    @Test
    fun `barging in never stops Claude's work`() {
        working()
        m.on(VoiceInput.EarlyReply("Here is the start."))
        val fx = m.on(VoiceInput.BargeIn)
        assertFalse(VoiceEffect.InterruptClaude in fx)
        assertEquals(1, m.state.awaiting)
        m.on(VoiceInput.Heard("and then", final = true))
        assertEquals(2, m.state.awaiting)
        // The interrupted reply's turn ends: nothing more is said for it.
        assertTrue(m.on(VoiceInput.ReplyReady("Here is the start.")).none { it is VoiceEffect.Speak })
    }

    @Test
    fun `the rest of the cut-off reply is dropped, not said later`() {
        speaking()
        m.on(VoiceInput.BargeIn)
        val fx = m.on(VoiceInput.Heard("stop", final = true))
        assertTrue(fx.none { it is VoiceEffect.Speak })
        assertEquals(null, m.state.queuedReply)
    }

    @Test
    fun `a reply arriving during the capture waits for the user`() {
        speaking()
        m.on(VoiceInput.Unprompted("By the way."))  // queued behind the reply being said
        m.on(VoiceInput.BargeIn)
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c3", "Bash", "Bash: ls")))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        val fx = m.on(VoiceInput.Heard("one thing", final = true))
        assertEquals(VoiceEffect.Send("one thing"), fx.first())
        assertEquals(VoicePhase.NEEDS_OK, m.state.phase)  // asked once they finished
    }

    @Test
    fun `a capture that hears nothing goes back to listening`() {
        speaking()
        m.on(VoiceInput.BargeIn)
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.HeardNothing))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertFalse(m.state.bargedIn)
    }

    @Test
    fun `with hold to talk Claude's voice isn't talked over`() {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.Heard("q", final = true))
        m.on(VoiceInput.ReplyReady("Answer."))
        assertFalse(m.state.hearsOverSpeech)
        assertTrue(m.on(VoiceInput.BargeIn).isEmpty())
        assertEquals(VoicePhase.SPEAKING, m.state.phase)
    }

    @Test
    fun `a late barge-in after Claude's voice ended does nothing`() {
        working()
        assertTrue(m.on(VoiceInput.BargeIn).isEmpty())
        speaking()
        m.on(VoiceInput.SpeechDone)
        assertTrue(m.on(VoiceInput.BargeIn).isEmpty())
    }

    @Test
    fun `talking over the question answers it`() {
        working()
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c4", "Bash", "Bash: ls")))
        assertTrue(m.state.hearsOverSpeech)
        assertEquals(listOf(VoiceEffect.StopSpeaking, VoiceEffect.CaptureBargeIn), m.on(VoiceInput.BargeIn))
        val fx = m.on(VoiceInput.Heard("yes", final = true))
        assertEquals(VoiceEffect.Answer("00000000000000c4", true), fx.first())
    }

    @Test
    fun `stop still works during the capture`() {
        speaking()
        m.on(VoiceInput.BargeIn)
        val fx = m.on(VoiceInput.StopWork)
        assertEquals(listOf(VoiceEffect.CancelListening, VoiceEffect.InterruptClaude), fx)
        assertEquals(VoicePhase.IDLE, m.state.phase)
    }
}
