package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A reply right after the recognizer was open (tap, listen along) is quiet on some phones: the recognizer's recording
 * session isn't gone yet when the voice starts. The reply waits a settle time from the mic's close, never longer
 * than [VoiceController.REPLY_SETTLE_MS], and never while the mic was closed long ago.
 */
class VoiceSettleTest {
    private lateinit var speech: ScriptedSpeech
    private lateinit var chat: VoiceControllerTest.RecordingChat
    private lateinit var voice: VoiceController
    private val waits = mutableListOf<Pair<Long, () -> Unit>>()
    private var now = 10_000L
    private var seq = 0L

    @BeforeEach
    fun setUp() {
        speech = ScriptedSpeech(async = false, autoFinish = false)
        chat = VoiceControllerTest.RecordingChat()
        voice = VoiceController(speech.input, speech.output, chat, later = { ms, b -> waits += ms to b },
            settleMs = VoiceController.REPLY_SETTLE_MS, clock = { now })
    }

    private fun user(id: String) = ChatEvent.User(++seq, 0.0, id, "", true, emptyList())
    private fun reply(text: String) = listOf(ChatEvent.Assistant(++seq, 0.0, "<spoken>$text</spoken>"),
        ChatEvent.TurnEnd(++seq, 0.0, true, false, null))

    /** Waits for the mic to reopen (listen along) and runs them; the last one is the mic gap. */
    private fun runAlongGaps() {
        val pending = waits.toList(); waits.clear(); pending.forEach { it.second() }
    }

    /** Tap, say something, status line done and the mic listening along while Claude works. */
    private fun tappedAndThinking() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run the tests")
        voice.onEvents(listOf(user("msg1")))
        speech.output.finishStatus()
        runAlongGaps()
        assertTrue(speech.input.listening)
    }

    private fun replyArrives(text: String = "All good.") = voice.onEvents(reply(text))

    @Test
    fun `after a tap the reply waits the settle time with the mic closed`() {
        tappedAndThinking()
        replyArrives()
        assertEquals(emptyList<String>(), speech.output.spoken)
        assertTrue(!speech.input.listening)
        assertEquals(listOf(VoiceController.REPLY_SETTLE_MS), waits.map { it.first })
        now += 700
        waits.single().second()
        assertEquals(listOf("All good."), speech.output.spoken)
    }

    @Test
    fun `only what is left of the settle time is waited`() {
        tappedAndThinking()
        speech.input.silence()  // the recognizer ended by itself (nothing heard): closed now
        now += 500
        replyArrives()
        assertEquals(listOf(VoiceController.REPLY_SETTLE_MS - 500), waits.map { it.first }.takeLast(1))
    }

    @Test
    fun `after hold to talk the reply is spoken at once`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("run the tests")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1")))
        speech.output.finishStatus()
        now += 5_000  // Claude worked a few seconds with the mic closed
        waits.clear()
        replyArrives()
        assertEquals(listOf("All good."), speech.output.spoken)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `a reply with no recognizer ever opened (typed) is spoken at once`() {
        voice.onEvents(listOf(user("t1").copy(voice = false)))
        voice.input(VoiceInput.Unprompted("Done."))
        assertEquals(listOf("By the way, Done."), speech.output.spoken)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `no waiting between one reply and the next, even right after`() {
        tappedAndThinking()
        replyArrives("First.")
        now += 700
        waits.single().second()
        waits.clear()
        // A queued second thing to say right after the first ends: the mic isn't involved any more.
        voice.input(VoiceInput.Unprompted("Second."))  // queued behind the one being said
        speech.output.finish()
        assertEquals(listOf("First.", "By the way, Second."), speech.output.spoken)
        assertTrue(waits.none { it.first == VoiceController.REPLY_SETTLE_MS })
    }

    @Test
    fun `the wait never exceeds the cap, even if the clock jumps back`() {
        tappedAndThinking()
        now -= 5_000
        replyArrives()
        assertEquals(listOf(VoiceController.REPLY_SETTLE_MS), waits.map { it.first })
    }

    @Test
    fun `the mic does not reopen during the wait`() {
        tappedAndThinking()
        val starts = speech.input.starts
        replyArrives()
        // Whatever delayed reopen was waiting (listen along's gap, a status line ending) does nothing now.
        speech.output.finishStatus()
        runAlongGaps()
        assertEquals(starts, speech.input.starts)
        assertTrue(speech.echoRisks.isEmpty())
    }

    @Test
    fun `a tap during the wait drops the reply and opens the mic`() {
        tappedAndThinking()
        replyArrives()
        val wait = waits.single().second
        voice.input(VoiceInput.CutIn)
        voice.input(VoiceInput.MicPressed)
        wait()
        assertEquals(emptyList<String>(), speech.output.spoken)
        assertEquals(VoicePhase.LISTENING, voice.state.value.phase)
    }

    @Test
    fun `stop during the wait says nothing`() {
        tappedAndThinking()
        replyArrives()
        val wait = waits.single().second
        voice.input(VoiceInput.StopWork)
        wait()
        assertEquals(emptyList<String>(), speech.output.spoken)
        assertEquals(1, chat.interrupts)
    }

    @Test
    fun `leaving speak mode during the wait says nothing`() {
        tappedAndThinking()
        replyArrives()
        val wait = waits.single().second
        voice.close()
        wait()
        assertEquals(emptyList<String>(), speech.output.spoken)
    }

    @Test
    fun `a newer reply replaces the one waiting`() {
        tappedAndThinking()
        replyArrives("Old.")
        val old = waits.single().second
        voice.input(VoiceInput.Unprompted("New."))  // queued behind the one the machine is saying
        old()
        assertEquals(listOf("Old."), speech.output.spoken)
        // Said once, never twice.
        assertEquals(1, speech.output.spoken.count { it == "Old." })
    }

    @Test
    fun `the user talking during the wait is taken as usual`() {
        tappedAndThinking()
        replyArrives()
        val wait = waits.single().second
        voice.input(VoiceInput.MicTapped)  // speaking: stops it, opens the mic
        runAlongGaps()
        assertTrue(speech.input.listening)
        speech.input.say("one more thing")
        wait()
        assertEquals(listOf("one more thing"), chat.sent.drop(1))
        assertEquals(emptyList<String>(), speech.output.spoken)
    }
}
