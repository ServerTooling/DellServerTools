package com.lilayam.dellservertools.core.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceStateMachineTest {
    private val m = VoiceStateMachine()

    @Test
    fun `hold to talk listens while held and sends on release`() {
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.MicPressed))
        assertEquals(MicMode.HOLD, m.state.mic)
        assertEquals(listOf(VoiceEffect.FinishListening), m.on(VoiceInput.MicReleased))
        assertEquals(listOf(VoiceEffect.Send("hello"), VoiceEffect.Status(VoiceStateMachine.SAY_HEARD)),
            m.on(VoiceInput.Heard(" hello ", final = true)))
        assertEquals(VoicePhase.THINKING, m.state.phase)
    }

    @Test
    fun `a tap keeps the mic open and a second tap closes it`() {
        m.on(VoiceInput.MicTapped)
        assertEquals(MicMode.OPEN, m.state.mic)
        assertEquals(listOf(VoiceEffect.CancelListening), m.on(VoiceInput.MicTapped))
        assertEquals(VoicePhase.IDLE, m.state.phase)
        assertEquals(MicMode.HOLD, m.state.mic)
    }

    @Test
    fun `silence with an open mic listens again, with hold it goes idle`() {
        m.on(VoiceInput.MicTapped)
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.HeardNothing))
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.MicReleased)
        assertTrue(m.on(VoiceInput.HeardNothing).isEmpty())
        assertEquals(VoicePhase.IDLE, m.state.phase)
    }

    @Test
    fun `listening never starts while speaking`() {
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.Heard("q", final = true))
        assertTrue(m.state.listeningAlong)  // hands-free: listening while Claude works
        val fx = m.on(VoiceInput.ReplyReady("Answer."))
        // The background mic closes before Claude talks.
        assertEquals(listOf(VoiceEffect.CancelListening, VoiceEffect.Speak("Answer.")), fx)
        assertFalse(m.state.listeningAlong)
        // Nothing but SpeechDone (or the mic or a cut-in, which stop the voice first) opens the recognizer.
        assertFalse(m.on(VoiceInput.Activity("x")).contains(VoiceEffect.StartListening))
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.SpeechDone))
    }

    @Test
    fun `a reply arriving while the user holds the mic waits until they finish`() {
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.Heard("q", final = true))
        m.on(VoiceInput.MicPressed)  // adding something while Claude works
        assertTrue(m.on(VoiceInput.ReplyReady("Answer.")).isEmpty())
        assertEquals("Answer.", m.state.queuedReply)
        m.on(VoiceInput.MicReleased)
        val fx = m.on(VoiceInput.Heard("and one more thing", final = true))
        assertEquals(listOf(VoiceEffect.Send("and one more thing"), VoiceEffect.Speak("Answer.")), fx)
        assertEquals(1, m.state.awaiting)
    }

    @Test
    fun `a stale reply after stopping is dropped`() {
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.Heard("q", final = true))
        m.on(VoiceInput.StopWork)
        assertTrue(m.on(VoiceInput.ReplyReady("Late.")).isEmpty())
        assertEquals(VoicePhase.IDLE, m.state.phase)
    }

    @Test
    fun `a blank reply skips speaking`() {
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.Heard("q", final = true))
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.ReplyReady(" ")))
    }

    @Test
    fun `listen failures show an error and close the mic`() {
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.ListenFailed("No speech recognizer"))
        assertEquals("No speech recognizer", m.state.error)
        assertEquals(VoicePhase.IDLE, m.state.phase)
        m.on(VoiceInput.MicTapped)
        assertNull(m.state.error)
    }

    @Test
    fun `the yes and no buttons answer the open question`() {
        m.on(VoiceInput.PermissionAsked(VoiceQuestion("p1", "Bash", "Bash: ls")))
        assertEquals(VoicePhase.NEEDS_OK, m.state.phase)
        val fx = m.on(VoiceInput.No)
        assertTrue(fx.contains(VoiceEffect.Answer("p1", false)))
        assertNull(m.state.question)
        assertTrue(m.on(VoiceInput.Yes).isEmpty())
    }

    @Test
    fun `the same question is asked once`() {
        val q = VoiceQuestion("p1", "Bash", "Bash: ls")
        assertTrue(m.on(VoiceInput.PermissionAsked(q)).isNotEmpty())
        assertTrue(m.on(VoiceInput.PermissionAsked(q)).isEmpty())
    }

    @Test
    fun `yes and no words`() {
        for (y in listOf("yes", "Yeah.", "OK go ahead", "sure thing", "allow it", "Do it!")) assertEquals(true, VoiceStateMachine.yesNo(y), y)
        for (n in listOf("no", "Nope", "don't", "do not do that", "stop", "cancel it", "never mind")) assertEquals(false, VoiceStateMachine.yesNo(n), n)
        for (x in listOf("", "what", "maybe", "yesterday", "know")) assertNull(VoiceStateMachine.yesNo(x), x)
    }

    @Test
    fun `questions are said in words, never the command`() {
        fun ask(tool: String) = VoiceStateMachine.askFor(VoiceQuestion("p", tool, "rm -rf /home/me/x"))
        assertEquals("Claude wants to run a command. Allow it? Say yes or no.", ask("Bash"))
        assertEquals("Claude wants to change a file. Allow it? Say yes or no.", ask("Edit"))
        assertEquals("Claude wants to use create issue. Allow it? Say yes or no.", ask("mcp__github__create_issue"))
        assertFalse(ask("Bash").contains("rm"))
    }

    @Test
    fun `still working is said only while Claude works with nothing else going on`() {
        assertTrue(m.on(VoiceInput.StillWorking).isEmpty())  // idle: nothing to wait for
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.MicReleased)
        m.on(VoiceInput.Heard("run the tests", final = true))
        assertEquals(listOf(VoiceEffect.Status("Still working.")), m.on(VoiceInput.StillWorking))
        m.on(VoiceInput.Activity("Bash: npm test", "Bash"))
        assertEquals(listOf(VoiceEffect.Status("Still working, running a command.")), m.on(VoiceInput.StillWorking))
        m.on(VoiceInput.ReplyReady("Done."))
        assertTrue(m.on(VoiceInput.StillWorking).isEmpty())  // speaking the reply
    }

    @Test
    fun `still working says what kind of thing Claude does, never the command`() {
        assertEquals("Still working, changing a file.", VoiceStateMachine.stillWorking("Edit"))
        assertEquals("Still working, using create issue.", VoiceStateMachine.stillWorking("mcp__github__create_issue"))
        assertEquals("Still working.", VoiceStateMachine.stillWorking("SomethingNew"))
        assertEquals("Still working.", VoiceStateMachine.stillWorking(""))
    }

    @Test
    fun `what Claude says by itself is spoken, and waits for a reply being said`() {
        assertEquals(listOf(VoiceEffect.Speak("By the way, The tests pass.")), m.on(VoiceInput.Unprompted("The tests pass.")))
        assertEquals(VoicePhase.SPEAKING, m.state.phase)
        assertTrue(m.on(VoiceInput.Unprompted("The docs are done.")).isEmpty())
        assertEquals(listOf(VoiceEffect.Speak("Also, The docs are done.")), m.on(VoiceInput.SpeechDone))
        assertTrue(m.on(VoiceInput.Unprompted(" ")).isEmpty())
    }

    @Test
    fun `an early reply is said at once and its turn's end says nothing more`() {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.MicReleased)
        m.on(VoiceInput.Heard("q", final = true))
        assertEquals(listOf(VoiceEffect.Speak("Answer.")), m.on(VoiceInput.EarlyReply("Answer.")))
        assertTrue(m.state.earlySaid)
        assertTrue(m.on(VoiceInput.EarlyReply("Answer again.")).isEmpty())  // once per turn
        assertTrue(m.on(VoiceInput.SpeechDone).isEmpty())
        assertEquals(VoicePhase.THINKING, m.state.phase)
        assertTrue(m.on(VoiceInput.StillWorking).isEmpty())
        assertTrue(m.on(VoiceInput.ReplyReady("Answer, reworded.")).isEmpty())
        assertEquals(VoicePhase.IDLE, m.state.phase)
        assertEquals(0, m.state.awaiting)
        assertFalse(m.state.earlySaid)
    }

    @Test
    fun `an early reply while the user holds the mic waits, and is said once`() {
        m.on(VoiceInput.MicTapped)
        m.on(VoiceInput.Heard("q", final = true))
        m.on(VoiceInput.MicPressed)
        assertTrue(m.on(VoiceInput.EarlyReply("Answer.")).isEmpty())
        assertTrue(m.on(VoiceInput.ReplyReady("Answer.")).isEmpty())
        m.on(VoiceInput.MicReleased)
        assertEquals(listOf(VoiceEffect.Send("more"), VoiceEffect.Speak("Answer.")),
            m.on(VoiceInput.Heard("more", final = true)))
    }

    @Test
    fun `an early reply with nothing awaited is stale and a retracted one leaves the reply to come`() {
        assertTrue(m.on(VoiceInput.EarlyReply("Old.")).isEmpty())
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.MicReleased)
        m.on(VoiceInput.Heard("q", final = true))
        m.on(VoiceInput.EarlyReply("Not yours."))
        m.on(VoiceInput.SpeechDone)
        m.on(VoiceInput.EarlyReplyRetracted)
        assertEquals(listOf(VoiceEffect.Speak("Yours.")), m.on(VoiceInput.ReplyReady("Yours.")))
    }
}
