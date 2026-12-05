package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatPartial
import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Hands-free end to end without Android: the user can talk while Claude works (sent at once as another message);
 * while Claude talks nothing listens, so the phone never takes its own voice for theirs and only a hand (the mic, a
 * tap, play/pause) interrupts it. A permission question is never answered by anything heard while it is said.
 */
class VoiceHandsFreeTest {
    private lateinit var speech: ScriptedSpeech
    private lateinit var chat: VoiceControllerTest.RecordingChat
    private lateinit var voice: VoiceController
    private var seq = 0L

    @BeforeEach
    fun setUp() {
        speech = ScriptedSpeech(async = false, autoFinish = false)
        chat = VoiceControllerTest.RecordingChat()
        voice = VoiceController(speech.input, speech.output, chat)
    }

    private fun user(id: String) = ChatEvent.User(++seq, 0.0, id, "", true, emptyList())
    private fun reply(text: String) = ChatEvent.Assistant(++seq, 0.0, text)
    private fun end() = ChatEvent.TurnEnd(++seq, 0.0, true, false, null)
    private val state get() = voice.state.value
    private fun noEcho() = assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())

    /** Hands-free: [words] sent and logged by the agent as the next message. */
    private fun asked(words: String = "tell me") {
        if (state.phase == VoicePhase.IDLE) voice.input(VoiceInput.MicTapped)
        speech.input.say(words)
        voice.onEvents(listOf(user("msg${chat.sent.size}")))
        speech.output.finishStatus()  // "One sec." said: the background mic opens
    }

    // ---------------------------------------------------------------- while Claude works

    @Test
    fun `talking while Claude works sends a new message right away`() {
        asked("run the tests")
        assertEquals(VoicePhase.THINKING, state.phase)
        assertTrue(speech.input.listening, "the mic closed while Claude works")
        speech.input.say("and then push")
        assertEquals(listOf("run the tests", "and then push"), chat.sent)
        assertEquals(2, state.awaiting)
        assertEquals(0, chat.interrupts)
        // Both replies are said, in order.
        voice.onEvents(listOf(user("msg2"), reply("<spoken>Tests pass.</spoken>"), end()))
        speech.output.finish()
        voice.onEvents(listOf(reply("<spoken>Pushed.</spoken>"), end()))
        assertEquals(listOf("Tests pass.", "Pushed."), speech.output.spoken)
        noEcho()
    }

    @Test
    fun `the background mic opens only once the status line has been said`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run the tests")
        assertEquals(listOf(VoiceStateMachine.SAY_HEARD), speech.output.statuses)
        assertFalse(speech.input.listening, "the mic is open while the phone says a status line")
        speech.output.finishStatus()
        assertTrue(speech.input.listening)
        assertEquals(listOf("run the tests"), chat.sent)
        assertEquals(VoicePhase.THINKING, state.phase)
        noEcho()
    }

    @Test
    fun `a still-working line pauses the background mic, which opens again after it`() {
        val timers = mutableListOf<() -> Unit>()
        voice = VoiceController(speech.input, speech.output, chat, timer = { _, b -> timers += b })
        asked("run the tests")
        assertTrue(speech.input.listening)
        timers.removeAt(timers.lastIndex).invoke()
        assertEquals(listOf(VoiceStateMachine.SAY_HEARD, "Still working."), speech.output.statuses)
        assertFalse(speech.input.listening)
        speech.output.finishStatus()
        assertTrue(speech.input.listening)
        speech.input.say("also check the logs")
        assertEquals(listOf("run the tests", "also check the logs"), chat.sent)
        noEcho()
    }

    @Test
    fun `no status line over the user talking along`() {
        val l = object : SpeechIn {
            var listener: SpeechIn.Listener? = null
            override fun start(listener: SpeechIn.Listener) { this.listener = listener }
            override fun finish() {}
            override fun cancel() { listener = null }
        }
        voice = VoiceController(l, speech.output, chat)
        voice.input(VoiceInput.MicTapped)
        l.listener!!.onFinal("first")
        speech.output.finishStatus()
        l.listener!!.onPartial("and")
        assertEquals(VoicePhase.LISTENING, state.phase)
        voice.input(VoiceInput.StillWorking)
        assertEquals(listOf(VoiceStateMachine.SAY_HEARD), speech.output.statuses)
        voice.onEvents(listOf(user("msg1"), reply("<spoken>Answer.</spoken>"), end()))
        assertTrue(speech.output.spoken.isEmpty(), "spoke over the user")
        l.listener!!.onFinal("and another")
        assertEquals(listOf("first", "and another"), chat.sent)
        assertEquals(listOf("Answer."), speech.output.spoken)
    }

    // ---------------------------------------------------------------- over Claude's voice

    /** Hands-free, Claude is saying [answer] (its turn over). */
    private fun claudeSaying(answer: String = "Here is a long answer about the build.") {
        asked()
        voice.onEvents(listOf(reply("<spoken>$answer</spoken>"), end()))
        assertTrue(speech.output.speaking)
    }

    private fun question(id: String) {
        voice.onEvents(listOf(ChatEvent.Permission(++seq, 0.0, id, "Bash", "Bash: git", "git")))
        assertEquals(VoicePhase.NEEDS_OK, state.phase)
        assertTrue(speech.output.speaking)
    }

    @Test
    fun `while Claude talks the mic is off and talking over it changes nothing`() {
        claudeSaying()
        assertFalse(speech.input.listening)
        speech.input.say("wait, use the other branch")
        assertTrue(speech.output.speaking, "the user's voice cut Claude off")
        assertEquals(VoicePhase.SPEAKING, state.phase)
        assertEquals(listOf("tell me"), chat.sent)
        assertEquals(0, chat.interrupts)
        noEcho()
    }

    @Test
    fun `hands-free, the mic opens again when Claude finishes and hears the user`() {
        claudeSaying()
        val starts = speech.input.starts
        speech.output.finish()
        assertTrue(speech.input.listening)
        assertEquals(starts + 1, speech.input.starts)
        assertEquals(VoicePhase.LISTENING, state.phase)
        speech.input.say("now push it")
        assertEquals("now push it", chat.sent.last())
        noEcho()
    }

    @Test
    fun `pressing the mic over Claude's voice stops it and listens`() {
        claudeSaying()
        voice.input(VoiceInput.MicPressed)
        assertFalse(speech.output.speaking)
        assertTrue(speech.input.listening)
        speech.input.say("wait, use the other branch")
        voice.input(VoiceInput.MicReleased)
        assertEquals("wait, use the other branch", chat.sent.last())
        assertEquals(0, chat.interrupts)  // only the phone went quiet
        noEcho()
    }

    @Test
    fun `tapping the mic over Claude's voice stops it and listens hands-free`() {
        claudeSaying()
        voice.input(VoiceInput.MicTapped)
        assertFalse(speech.output.speaking)
        assertTrue(speech.input.listening)
        speech.input.say("stop")  // a word the reply never said: the user's
        assertEquals("stop", chat.sent.last())
        noEcho()
    }

    @Test
    fun `a tap anywhere still cuts Claude's voice short`() {
        claudeSaying()
        voice.input(VoiceInput.CutIn)
        assertFalse(speech.output.speaking)
        assertTrue(speech.input.listening)
    }

    @Test
    fun `talking over the question neither cuts it off nor answers it`() {
        asked("delete the branch")
        question("00000000000000d1")
        assertFalse(speech.input.listening)
        speech.input.say("yes")
        assertTrue(speech.output.speaking)
        assertTrue(chat.answers.isEmpty())
        // Its own "yes" is gone with it: once it has been said the mic listens afresh.
        speech.output.finish()
        assertTrue(speech.input.listening)
        assertTrue(chat.answers.isEmpty())
        speech.input.say("no")
        assertEquals(listOf("00000000000000d1 false"), chat.answers)
        noEcho()
    }

    @Test
    fun `a yes from a recognizer left over from before the question never approves`() {
        val l = object : SpeechIn {
            val listeners = mutableListOf<SpeechIn.Listener>()
            override fun start(listener: SpeechIn.Listener) { listeners += listener }
            override fun finish() {}
            override fun cancel() {}
        }
        voice = VoiceController(l, speech.output, chat)
        voice.input(VoiceInput.MicTapped)
        l.listeners.last().onFinal("delete the branch")
        voice.onEvents(listOf(user("msg0")))
        speech.output.finishStatus()
        val along = l.listeners.last()  // the background mic while Claude works
        voice.onEvents(listOf(ChatEvent.Permission(++seq, 0.0, "00000000000000d3", "Bash", "Bash: git", "git")))
        assertTrue(speech.output.speaking)
        // The cancelled recognizer reports late, and the phone's own "yes" too: neither is an answer.
        along.onPartial("yes")
        along.onFinal("yes")
        assertTrue(chat.answers.isEmpty())
        assertEquals(VoicePhase.NEEDS_OK, state.phase)
        speech.output.finish()
        along.onFinal("yes")  // still the old one, after the question: ignored too
        assertTrue(chat.answers.isEmpty())
        l.listeners.last().onFinal("yes")
        assertEquals(listOf("00000000000000d3 true"), chat.answers)
    }

    @Test
    fun `pressing or tapping the mic during the question stops it and listens for the answer`() {
        for (press in listOf(VoiceInput.MicPressed, VoiceInput.MicTapped)) {
            setUp()
            asked("delete the branch")
            question("00000000000000d2")
            voice.input(press)
            assertFalse(speech.output.speaking, "$press")
            assertTrue(speech.input.listening, "$press")
            speech.input.say("yes")
            if (press == VoiceInput.MicPressed) voice.input(VoiceInput.MicReleased)
            assertEquals(listOf("00000000000000d2 true"), chat.answers, "$press")
            noEcho()
        }
    }

    @Test
    fun `the echo of the question is not taken for an answer`() {
        asked("delete the branch")
        question("00000000000000d4")
        speech.output.finish()
        speech.input.say("say yes or no")
        assertTrue(chat.answers.isEmpty())
        assertEquals(VoicePhase.NEEDS_OK, state.phase)
    }

    @Test
    fun `the stop button still stops Claude, mic and voice`() {
        claudeSaying()
        voice.input(VoiceInput.StopWork)
        assertEquals(1, chat.interrupts)
        assertFalse(speech.output.speaking)
        assertFalse(speech.input.listening)
        assertEquals(VoicePhase.IDLE, state.phase)
    }
}
