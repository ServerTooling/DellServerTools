package com.lilayam.dellservertools.core.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Hands-free in the state machine: talking while Claude works is heard, talking over Claude's voice is not (only the
 * mic, a tap or play/pause interrupts it).
 */
class VoiceHandsFreeMachineTest {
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

    // ---------------------------------------------------------------- over Claude's voice: only a hand interrupts

    /** Every input the user's voice can produce, with the mic open or not. */
    private val voiceInputs = listOf(
        VoiceInput.Heard("stop", final = false), VoiceInput.Heard("stop", final = true),
        VoiceInput.Heard("yes", final = false), VoiceInput.Heard("yes", final = true),
        VoiceInput.HeardNothing, VoiceInput.ListenFailed("x"),
    )

    @Test
    fun `hands-free, nothing listens while Claude talks and no voice cuts it off`() {
        speaking()
        for (i in voiceInputs) {
            val fx = m.on(i)
            assertTrue(fx.isEmpty(), "$i: $fx")
            assertEquals(VoicePhase.SPEAKING, m.state.phase, "$i")
        }
    }

    @Test
    fun `no voice cuts the question off, nor answers it, while it is said`() {
        working()
        val fx = m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c4", "Bash", "Bash: ls")))
        assertFalse(VoiceEffect.StartListening in fx)
        assertTrue(m.state.asking)
        for (i in voiceInputs) {
            val out = m.on(i)
            assertTrue(out.isEmpty(), "$i: $out")
            assertEquals(VoicePhase.NEEDS_OK, m.state.phase, "$i")
        }
        assertEquals("", m.state.heard)
    }

    @Test
    fun `the yes-or-no repeat is not listened to while it is said either`() {
        working()
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c5", "Bash", "Bash: ls")))
        m.on(VoiceInput.SpeechDone)
        assertEquals(listOf(VoiceEffect.Speak(VoiceStateMachine.SAY_YES_OR_NO)), m.on(VoiceInput.Heard("maybe", final = true)))
        assertTrue(m.state.asking)
        assertTrue(m.on(VoiceInput.Heard("yes", final = true)).isEmpty())
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.SpeechDone))
        assertEquals(VoiceEffect.Answer("00000000000000c5", true), m.on(VoiceInput.Heard("yes", final = true)).first())
    }

    @Test
    fun `once the question has been said the mic listens and yes answers it`() {
        working()
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c6", "Bash", "Bash: ls")))
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.SpeechDone))
        assertFalse(m.state.asking)
        assertEquals(VoiceEffect.Answer("00000000000000c6", true), m.on(VoiceInput.Heard("yes", final = true)).first())
    }

    @Test
    fun `pressing the mic while Claude talks stops it and listens`() {
        speaking()
        assertEquals(listOf(VoiceEffect.StopSpeaking, VoiceEffect.StartListening), m.on(VoiceInput.MicPressed))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertEquals(MicMode.HOLD, m.state.mic)
    }

    @Test
    fun `tapping the mic while Claude talks stops it and listens hands-free`() {
        speaking()
        assertEquals(listOf(VoiceEffect.StopSpeaking, VoiceEffect.StartListening), m.on(VoiceInput.MicTapped))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertEquals(MicMode.OPEN, m.state.mic)
    }

    @Test
    fun `pressing or tapping the mic during the question stops it and listens for the answer`() {
        for (press in listOf(VoiceInput.MicPressed, VoiceInput.MicTapped)) {
            val m = VoiceStateMachine()
            m.on(VoiceInput.MicTapped)
            m.on(VoiceInput.Heard("q", final = true))
            m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c7", "Bash", "Bash: ls")))
            assertEquals(listOf(VoiceEffect.StopSpeaking, VoiceEffect.StartListening), m.on(press), "$press")
            assertEquals(VoicePhase.NEEDS_OK, m.state.phase)
            assertFalse(m.state.asking)
            assertEquals(VoiceEffect.Answer("00000000000000c7", false), m.on(VoiceInput.Heard("no", final = true)).first())
        }
    }

    @Test
    fun `tapping the mic once the question was said changes nothing`() {
        working()
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c8", "Bash", "Bash: ls")))
        m.on(VoiceInput.SpeechDone)
        assertTrue(m.on(VoiceInput.MicTapped).isEmpty())
    }

    @Test
    fun `a cut-in or the play-pause button still stops Claude's voice`() {
        speaking()
        assertEquals(listOf(VoiceEffect.StopSpeaking, VoiceEffect.StartListening), m.on(VoiceInput.CutIn))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
    }

    @Test
    fun `hands-free, the mic opens again once Claude's voice ends`() {
        speaking()
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.SpeechDone))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
    }

    @Test
    fun `the yes and no buttons answer the question even while it is said`() {
        working()
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("00000000000000c9", "Bash", "Bash: ls")))
        val fx = m.on(VoiceInput.Yes)
        assertTrue(VoiceEffect.Answer("00000000000000c9", true) in fx)
    }
}
