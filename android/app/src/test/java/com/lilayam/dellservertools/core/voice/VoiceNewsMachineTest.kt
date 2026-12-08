package com.lilayam.dellservertools.core.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Helper news (a turn Claude started itself) against the user's own conversation: the answer to the user's message is
 * always said first, news never talks over anyone and never cuts anything off, and the app adds the lead-in.
 */
class VoiceNewsMachineTest {
    private var name = ""
    private val m = VoiceStateMachine(callName = { name })

    /** A message sent by hold to talk: THINKING with one reply awaited. */
    private fun asked(text: String = "q") {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.MicReleased)
        m.on(VoiceInput.Heard(text, final = true))
    }

    private fun spoke(fx: List<VoiceEffect>) = fx.filterIsInstance<VoiceEffect.Speak>().map { it.text }

    @Test
    fun `news into silence is said at once, with the lead-in`() {
        assertEquals(listOf(VoiceEffect.Speak("By the way, The tests pass.")), m.on(VoiceInput.Unprompted("The tests pass.")))
        assertEquals(VoicePhase.SPEAKING, m.state.phase)
    }

    @Test
    fun `news into an open mic turns the recognizer off before it is said, and listens again after`() {
        m.on(VoiceInput.MicTapped)
        assertEquals(VoicePhase.LISTENING, m.state.phase)
        assertEquals(listOf(VoiceEffect.CancelListening, VoiceEffect.Speak("By the way, Done.")),
            m.on(VoiceInput.Unprompted("Done.")))
        assertEquals(VoicePhase.SPEAKING, m.state.phase)
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.SpeechDone))
        assertEquals(VoicePhase.LISTENING, m.state.phase)
    }

    @Test
    fun `with a name the lead-in greets by it, trimmed and capped`() {
        name = "  Sam   "
        assertEquals(listOf("Hey Sam, by the way, Done."), spoke(m.on(VoiceInput.Unprompted("Done."))))
        assertEquals("", VoiceName.clean("   "))
        assertEquals("Mary Ann", VoiceName.clean(" Mary \n Ann "))
        assertEquals(VoiceName.MAX_LENGTH, VoiceName.clean("x".repeat(500)).length)
        assertEquals("Sam", VoiceName.clean("Sam\u0007"))
    }

    @Test
    fun `an empty name is no name`() {
        name = ""
        assertEquals("By the way, Done.", VoiceStateMachine.newsText(listOf("Done"), also = false, name = ""))
        assertEquals("Hey Sam, by the way, A. Also, B.", VoiceStateMachine.newsText(listOf("A.", "B"), also = false, name = "Sam"))
        assertEquals("Also, A.", VoiceStateMachine.newsText(listOf("A."), also = true, name = "Sam"))
    }

    @Test
    fun `news that arrives while a reply is awaited waits, and is said after the reply`() {
        asked()
        assertTrue(m.on(VoiceInput.Unprompted("The build is done.")).isEmpty())
        assertEquals(listOf("The build is done."), m.state.news)
        assertEquals(listOf("Answer."), spoke(m.on(VoiceInput.ReplyReady("Answer."))))
        assertEquals(listOf("By the way, The build is done."), spoke(m.on(VoiceInput.SpeechDone)))
        assertTrue(m.state.news.isEmpty())
        assertTrue(m.on(VoiceInput.SpeechDone).isEmpty())
        assertEquals(VoicePhase.IDLE, m.state.phase)
    }

    @Test
    fun `several news items wait in order and are said in one go`() {
        asked()
        m.on(VoiceInput.Unprompted("First thing."))
        m.on(VoiceInput.Unprompted("Second thing."))
        assertEquals(listOf("First thing.", "Second thing."), m.state.news)
        m.on(VoiceInput.ReplyReady("Answer."))
        assertEquals(listOf("By the way, First thing. Also, Second thing."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `news that waited while the user talked stays waiting while their message is awaited`() {
        m.on(VoiceInput.MicPressed)
        assertTrue(m.on(VoiceInput.Unprompted("Helper A done.")).isEmpty())  // never over the user
        m.on(VoiceInput.Unprompted("Helper B done."))  // does not replace the first
        assertEquals(listOf("Helper A done.", "Helper B done."), m.state.news)
        m.on(VoiceInput.MicReleased)
        val fx = m.on(VoiceInput.Heard("what about the docs", final = true))
        assertEquals(listOf(VoiceEffect.Send("what about the docs"), VoiceEffect.Status(VoiceStateMachine.SAY_HEARD)), fx)
        assertEquals(2, m.state.news.size)
        assertEquals(listOf("The docs are fine."), spoke(m.on(VoiceInput.ReplyReady("The docs are fine."))))
        assertEquals(listOf("By the way, Helper A done. Also, Helper B done."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `a reply that waited for the talking user is said first, and news still waits for their next reply`() {
        asked()
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.Unprompted("News."))
        assertTrue(m.on(VoiceInput.ReplyReady("Answer one.")).isEmpty())
        assertEquals("Answer one.", m.state.queuedReply)
        m.on(VoiceInput.MicReleased)
        val fx = m.on(VoiceInput.Heard("and another", final = true))
        assertEquals(listOf("Answer one."), spoke(fx))
        assertTrue(m.on(VoiceInput.SpeechDone).isEmpty())  // the second message is awaited: the news waits
        assertEquals(listOf("Answer two."), spoke(m.on(VoiceInput.ReplyReady("Answer two."))))
        assertEquals(listOf("By the way, News."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `a reply that arrives while news is being said never cuts it off`() {
        // A reply is awaited, but the news has waited too long and is being said when the reply comes.
        asked()
        m.on(VoiceInput.Unprompted("Helper done."))
        val said = spoke(m.on(VoiceInput.NewsOverdue))
        assertEquals(listOf("By the way, Helper done."), said)
        val fx = m.on(VoiceInput.ReplyReady("The answer."))
        assertFalse(fx.contains(VoiceEffect.StopSpeaking), "news cut off by a reply")
        assertTrue(spoke(fx).isEmpty())
        assertEquals("The answer.", m.state.queuedReply)
        // Said at once when the news is over.
        assertEquals(listOf("The answer."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `news arriving while news is said follows with Also`() {
        m.on(VoiceInput.Unprompted("First."))
        assertTrue(m.on(VoiceInput.Unprompted("Second.")).isEmpty())
        assertEquals(listOf("Also, Second."), spoke(m.on(VoiceInput.SpeechDone)))
        m.on(VoiceInput.SpeechDone)
        // A fresh item after a quiet gap opens with the lead-in again.
        assertEquals(listOf("By the way, Third."), spoke(m.on(VoiceInput.Unprompted("Third."))))
    }

    @Test
    fun `news arriving while a reply is said waits for it`() {
        asked()
        m.on(VoiceInput.ReplyReady("Answer."))
        assertTrue(m.on(VoiceInput.Unprompted("News.")).isEmpty())
        assertEquals(listOf("By the way, News."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `a failed turn does not leave news stuck`() {
        asked()
        m.on(VoiceInput.Unprompted("News."))
        assertEquals(listOf(VoiceStateMachine.SAY_FAILED), spoke(m.on(VoiceInput.TurnEnded(interrupted = false, error = "boom"))))
        assertEquals(listOf("By the way, News."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `a turn that ends stopped says its news at once`() {
        asked()
        m.on(VoiceInput.Unprompted("News."))
        assertEquals(listOf("By the way, News."), spoke(m.on(VoiceInput.TurnEnded(interrupted = true, error = null))))
    }

    @Test
    fun `stop keeps the news (helpers keep running) and says it, but drops what was awaited`() {
        asked()
        m.on(VoiceInput.Unprompted("Helper done."))
        val fx = m.on(VoiceInput.StopWork)
        assertTrue(fx.contains(VoiceEffect.InterruptClaude))
        assertEquals(listOf("By the way, Helper done."), spoke(fx))
        assertEquals(0, m.state.awaiting)
        assertTrue(m.state.news.isEmpty())
        // The reply of the stopped turn never turns up as speech (stale).
        assertTrue(m.on(VoiceInput.ReplyReady("Too late.")).isEmpty())
    }

    @Test
    fun `stop while news is said is the user's hand so that news is gone and news still waiting is kept`() {
        m.on(VoiceInput.Unprompted("First."))
        m.on(VoiceInput.Unprompted("Second."))  // waits behind the first
        val fx = m.on(VoiceInput.StopWork)
        assertTrue(fx.contains(VoiceEffect.StopSpeaking))
        assertEquals(listOf("By the way, Second."), spoke(fx))
    }

    @Test
    fun `a cut-in on news does not force the rest on the user, and it is said after their next exchange`() {
        m.on(VoiceInput.Unprompted("First."))
        m.on(VoiceInput.Unprompted("Second."))
        val fx = m.on(VoiceInput.CutIn)
        assertTrue(fx.contains(VoiceEffect.StopSpeaking))
        assertTrue(spoke(fx).isEmpty())
        assertEquals(listOf("Second."), m.state.news)
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.MicReleased)
        m.on(VoiceInput.Heard("hello", final = true))
        m.on(VoiceInput.ReplyReady("Hi."))
        assertEquals(listOf("By the way, Second."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `a permission question keeps its priority over news and nothing is heard while it is said`() {
        asked()
        m.on(VoiceInput.Unprompted("News."))
        val q = VoiceQuestion("p1", "Bash", "Bash: npm test")
        val fx = m.on(VoiceInput.PermissionAsked(q))
        assertEquals(listOf(VoiceStateMachine.askFor(q)), spoke(fx))
        assertTrue(m.state.asking)
        // Words while it is said are the phone's own voice or old: never an answer.
        assertTrue(m.on(VoiceInput.Heard("yes", final = true)).isEmpty())
        assertEquals(VoicePhase.NEEDS_OK, m.state.phase)
        // News arriving now still waits.
        assertTrue(m.on(VoiceInput.Unprompted("More news.")).isEmpty())
        assertEquals(listOf(VoiceEffect.StartListening), m.on(VoiceInput.SpeechDone))
        val ans = m.on(VoiceInput.Heard("yes", final = true))
        assertTrue(ans.contains(VoiceEffect.Answer("p1", true)))
        // The reply of the awaited message comes first, then the news.
        assertEquals(listOf("Answer."), spoke(m.on(VoiceInput.ReplyReady("Answer."))))
        assertEquals(listOf("By the way, News. Also, More news."), spoke(m.on(VoiceInput.SpeechDone)))
    }

    @Test
    fun `a question arriving while news is said stops it and brings the news back after the answer`() {
        m.on(VoiceInput.Unprompted("Helper done."))
        val q = VoiceQuestion("p1", "Bash", "Bash: ls")
        val fx = m.on(VoiceInput.PermissionAsked(q))
        assertTrue(fx.contains(VoiceEffect.StopSpeaking))
        assertEquals(listOf("Helper done."), m.state.news)
        assertEquals(null, m.state.queuedReply)
        m.on(VoiceInput.SpeechDone)
        val after = m.on(VoiceInput.Yes)
        assertEquals(listOf("By the way, Helper done."), spoke(after))
    }

    @Test
    fun `a question that waited for the talking user is asked before the news`() {
        m.on(VoiceInput.MicPressed)
        m.on(VoiceInput.Unprompted("News."))
        val q = VoiceQuestion("p1", "Bash", "Bash: ls")
        m.on(VoiceInput.PermissionAsked(q))
        m.on(VoiceInput.MicReleased)
        val fx = m.on(VoiceInput.Heard("hi", final = true))
        assertEquals(listOf(VoiceStateMachine.askFor(q)), spoke(fx))
        assertEquals(listOf("News."), m.state.news)
    }

    @Test
    fun `overdue news is said into a quiet moment, not over the user, and not twice`() {
        asked()
        m.on(VoiceInput.Unprompted("News."))
        m.on(VoiceInput.MicPressed)  // the user talks when the timer fires
        assertTrue(m.on(VoiceInput.NewsOverdue).isEmpty())
        m.on(VoiceInput.MicReleased)
        m.on(VoiceInput.HeardNothing)  // they said nothing after all; the reply is still awaited
        assertEquals(listOf("By the way, News."), spoke(m.on(VoiceInput.NewsOverdue)))
        assertTrue(m.on(VoiceInput.NewsOverdue).isEmpty())
    }

    @Test
    fun `blank news says nothing`() {
        assertTrue(m.on(VoiceInput.Unprompted("  ")).isEmpty())
        assertTrue(m.state.news.isEmpty())
    }
}
