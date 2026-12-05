package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Every way the user can interrupt or talk over speak mode, in each phase: while Claude talks, while the user
 * talks, while Claude works and while a question is open. Whatever the timing, the user is never cut off, the phone
 * never listens to itself, the right words go to Claude, and nothing stale is said.
 */
class VoiceInterruptionsTest {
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
    private fun end(ok: Boolean = true, interrupted: Boolean = false) = ChatEvent.TurnEnd(++seq, 0.0, ok, interrupted, null)
    private fun question(id: String) = ChatEvent.Permission(++seq, 0.0, id, "Bash", "Bash: npm test", "npm test")
    private val state get() = voice.state.value
    private val ask = "Claude wants to run a command. Allow it? Say yes or no."

    /** Hands-free: the user asked something and Claude is now saying [answer]. */
    private fun claudeSaying(answer: String = "A long answer.", heard: String = "tell me") {
        voice.input(VoiceInput.MicTapped)
        speech.input.say(heard)
        val id = "msg${chat.sent.size}"
        voice.onEvents(listOf(user(id), reply("<spoken>$answer</spoken>"), end()))
        assertTrue(speech.output.speaking)
    }

    private fun noEcho() = assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())

    // ---------------------------------------------------------------- while Claude talks

    @Test
    fun `tapping the screen while Claude talks stops it and listens`() {
        claudeSaying()
        voice.input(VoiceInput.CutIn)
        assertFalse(speech.output.speaking)
        assertEquals(VoicePhase.LISTENING, state.phase)
        speech.input.say("wait, stop")
        assertEquals("wait, stop", chat.sent.last())
        noEcho()
    }

    @Test
    fun `the steering-wheel button does the same as a tap`() {
        claudeSaying()
        val before = speech.log.size
        voice.input(VoiceInput.CutIn)  // what VoiceService sends for play/pause
        assertEquals(listOf("stop", "listen"), speech.log.drop(before))
    }

    @Test
    fun `cutting in with hold-to-talk goes quiet instead of listening`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("tell me")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), reply("<spoken>Long.</spoken>"), end()))
        voice.input(VoiceInput.CutIn)
        assertEquals(VoicePhase.IDLE, state.phase)
        assertEquals(2, speech.input.starts)  // the first run, and the one after the pause while held; none after
    }

    @Test
    fun `holding the mic while Claude talks stops it first, then sends what is said`() {
        claudeSaying()
        voice.input(VoiceInput.MicPressed)
        speech.input.say("actually do this instead")
        voice.input(VoiceInput.MicReleased)
        assertTrue(speech.log.indexOf("stop") < speech.log.lastIndexOf("listen"))
        assertEquals("actually do this instead", chat.sent.last())
        noEcho()
    }

    @Test
    fun `stop while Claude talks silences it and stops the work`() {
        claudeSaying()
        voice.input(VoiceInput.StopWork)
        assertFalse(speech.output.speaking)
        assertEquals(1, chat.interrupts)
        assertEquals(VoicePhase.IDLE, state.phase)
    }

    @Test
    fun `cutting in twice in a row is harmless`() {
        claudeSaying()
        voice.input(VoiceInput.CutIn)
        voice.input(VoiceInput.CutIn)  // nothing heard yet: closes the open mic
        assertEquals(VoicePhase.IDLE, state.phase)
        voice.input(VoiceInput.CutIn)  // and opens it again
        assertEquals(VoicePhase.LISTENING, state.phase)
        noEcho()
    }

    @Test
    fun `the engine finishing just after a cut-in starts nothing`() {
        claudeSaying()
        val starts = speech.input.starts
        voice.input(VoiceInput.CutIn)
        speech.output.finish()  // a late "done" from the speech engine
        assertEquals(starts + 1, speech.input.starts)
        assertEquals(VoicePhase.LISTENING, state.phase)
    }

    // ---------------------------------------------------------------- while the user talks

    @Test
    fun `a reply that arrives while the user holds the mic waits for them`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("first question")
        voice.input(VoiceInput.MicPressed)  // adding to it while Claude works
        val pressed = speech.log.size
        voice.onEvents(listOf(user("msg1"), reply("<spoken>First answer.</spoken>"), end()))
        assertTrue(speech.output.spoken.isEmpty(), "spoke over the user")
        assertFalse(speech.log.drop(pressed).contains("cancel"), "cut the user off")
        speech.input.say("and the second")
        voice.input(VoiceInput.MicReleased)
        assertEquals(listOf("first question", "and the second"), chat.sent)
        assertEquals(listOf("First answer."), speech.output.spoken)
        noEcho()
    }

    @Test
    fun `a question that arrives after the user started talking hands-free waits for them`() {
        val l = object : SpeechIn {
            var listener: SpeechIn.Listener? = null
            override fun start(listener: SpeechIn.Listener) { this.listener = listener }
            override fun finish() {}
            override fun cancel() { listener = null }
        }
        voice = VoiceController(l, speech.output, chat)
        voice.input(VoiceInput.MicTapped)  // hands-free, listening
        l.listener!!.onPartial("and also")  // words already heard
        voice.onEvents(listOf(question("00000000000000a3")))  // e.g. from a message typed on another phone
        assertTrue(speech.output.spoken.isEmpty())
        assertTrue(l.listener != null, "the user was cut off")
        l.listener!!.onFinal("and also this")
        assertEquals(listOf("and also this"), chat.sent)
        assertEquals(listOf(ask), speech.output.spoken)
    }

    @Test
    fun `a reply that arrives while the open mic hears nothing is said right away`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("question")
        voice.input(VoiceInput.MicTapped)
        voice.input(VoiceInput.MicTapped)  // open mic, silence so far
        voice.onEvents(listOf(user("msg1"), reply("<spoken>Answer.</spoken>"), end()))
        assertEquals(listOf("Answer."), speech.output.spoken)
        noEcho()
    }

    @Test
    fun `a question that arrives while the user talks is asked once they finish`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run the tests")
        voice.input(VoiceInput.MicPressed)
        voice.onEvents(listOf(user("msg1"), question("00000000000000a1")))
        assertTrue(speech.output.spoken.isEmpty())
        speech.input.say("and then push")
        voice.input(VoiceInput.MicReleased)
        assertEquals(listOf(ask), speech.output.spoken)
        assertEquals(VoicePhase.NEEDS_OK, state.phase)
        speech.output.finish()
        speech.input.say("yes")
        assertEquals(listOf("00000000000000a1 true"), chat.answers)
    }

    @Test
    fun `releasing the mic without saying anything still says what waited`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("question")
        voice.input(VoiceInput.MicPressed)
        voice.onEvents(listOf(user("msg1"), reply("<spoken>Answer.</spoken>"), end()))
        voice.input(VoiceInput.MicReleased)  // nothing heard
        assertEquals(listOf("Answer."), speech.output.spoken)
    }

    @Test
    fun `a question answered on the screen while the user talks is never asked`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("go")
        voice.input(VoiceInput.MicPressed)
        voice.onEvents(listOf(user("msg1"), question("00000000000000a2")))
        voice.onEvents(listOf(ChatEvent.PermissionAnswer(++seq, 0.0, "00000000000000a2", true, false)))
        voice.input(VoiceInput.MicReleased)
        assertTrue(speech.output.spoken.isEmpty())
    }

    // ---------------------------------------------------------------- while Claude works

    @Test
    fun `talking while Claude works sends another message, and both replies are said in order`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("first")
        voice.input(VoiceInput.MicReleased)
        voice.input(VoiceInput.MicPressed)
        speech.input.say("second")
        voice.input(VoiceInput.MicReleased)
        // The agent logs both messages at once, then answers them one turn at a time.
        voice.onEvents(listOf(user("msg1"), user("msg2"), reply("<spoken>One.</spoken>"), end()))
        assertEquals(listOf("One."), speech.output.spoken)
        speech.output.finish()
        assertEquals(VoicePhase.THINKING, state.phase)  // still waiting for the second
        voice.onEvents(listOf(reply("<spoken>Two.</spoken>"), end()))
        assertEquals(listOf("One.", "Two."), speech.output.spoken)
        speech.output.finish()
        assertEquals(VoicePhase.IDLE, state.phase)
    }

    @Test
    fun `stop while Claude works says nothing stale afterwards`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("long job")
        voice.input(VoiceInput.MicReleased)
        // Halfway through, nothing complete to say yet (a finished <spoken> part would be said at once).
        voice.onEvents(listOf(user("msg1"), reply("Halfway.")))
        voice.input(VoiceInput.StopWork)
        voice.onEvents(listOf(end(ok = false, interrupted = true)))
        assertTrue(speech.output.spoken.isEmpty())
        assertEquals(VoicePhase.IDLE, state.phase)
        assertEquals(1, chat.interrupts)
    }

    @Test
    fun `a turn stopped from another phone ends the wait quietly`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("job")
        voice.onEvents(listOf(user("msg1"), reply("partial"), end(ok = false, interrupted = true)))
        assertTrue(speech.output.spoken.isEmpty())
        assertEquals(VoicePhase.LISTENING, state.phase)  // hands-free carries on
    }

    @Test
    fun `stopping with messages queued drops all their turns`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("one")
        voice.input(VoiceInput.MicReleased)
        voice.input(VoiceInput.MicPressed)
        speech.input.say("two")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), user("msg2"), end(ok = false, interrupted = true)))
        assertEquals(0, state.awaiting)
        assertEquals(VoicePhase.IDLE, state.phase)
    }

    @Test
    fun `an older turn still running when speak mode opened is not taken for the new one`() {
        voice.seed(listOf(ChatEvent.User(++seq, 0.0, "typed-before", "x", false, emptyList())))
        voice.input(VoiceInput.MicPressed)
        speech.input.say("new question")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), reply("Typed answer."), end()))
        assertTrue(speech.output.spoken.isEmpty())
        voice.onEvents(listOf(reply("<spoken>New answer.</spoken>"), end()))
        assertEquals(listOf("New answer."), speech.output.spoken)
    }

    @Test
    fun `Claude going to sleep ends the wait`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("q")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), ChatEvent.Status(++seq, 0.0, "stopped")))
        assertEquals(VoicePhase.IDLE, state.phase)
        assertEquals(0, state.awaiting)
    }

    // ---------------------------------------------------------------- while a question is open

    @Test
    fun `cutting the question short listens for the answer at once`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run it")
        voice.onEvents(listOf(user("msg1"), question("00000000000000b1")))
        voice.input(VoiceInput.CutIn)
        assertFalse(speech.output.speaking)
        speech.input.say("yes")
        assertEquals(listOf("00000000000000b1 true"), chat.answers)
        noEcho()
    }

    @Test
    fun `holding the mic during the question answers it by voice`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("run it")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), question("00000000000000b2")))
        voice.input(VoiceInput.MicPressed)
        speech.input.say("no")
        voice.input(VoiceInput.MicReleased)
        assertEquals(listOf("00000000000000b2 false"), chat.answers)
        noEcho()
    }

    @Test
    fun `the yes button works while the question is still being said`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run it")
        voice.onEvents(listOf(user("msg1"), question("00000000000000b3")))
        voice.input(VoiceInput.Yes)
        assertFalse(speech.output.speaking)
        assertEquals(listOf("00000000000000b3 true"), chat.answers)
        assertEquals(VoicePhase.THINKING, state.phase)
    }

    @Test
    fun `a question interrupts Claude's voice, and the rest of the reply is said after`() {
        claudeSaying("Here is what I found.")
        voice.input(VoiceInput.MicPressed)
        speech.input.say("now run the tests")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), question("00000000000000b4")))
        assertEquals(ask, speech.output.spoken.last())
        voice.input(VoiceInput.Yes)
        voice.onEvents(listOf(reply("<spoken>Tests pass.</spoken>"), end()))
        assertEquals("Tests pass.", speech.output.spoken.last())
        noEcho()
    }

    @Test
    fun `stop during the question cancels it`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run it")
        voice.onEvents(listOf(user("msg1"), question("00000000000000b5")))
        voice.input(VoiceInput.StopWork)
        assertFalse(speech.output.speaking)
        assertEquals(1, chat.interrupts)
        assertTrue(chat.answers.isEmpty())  // the agent denies open questions itself on stop
        assertEquals(VoicePhase.IDLE, state.phase)
    }

    @Test
    fun `silence after the question keeps the buttons without nagging`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run it")
        voice.onEvents(listOf(user("msg1"), question("00000000000000b6")))
        speech.output.finish()
        speech.input.silence()
        assertEquals(VoicePhase.NEEDS_OK, state.phase)
        assertEquals(1, speech.output.spoken.size)
    }
}
