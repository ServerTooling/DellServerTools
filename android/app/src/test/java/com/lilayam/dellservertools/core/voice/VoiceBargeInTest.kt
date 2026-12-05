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
 * Always-on listening end to end without Android: hands-free, the user can talk while Claude works (sent at once as
 * another message) and over Claude's voice (which stops at once; the rest of that reply isn't said), and the phone
 * never takes its own voice for theirs.
 */
class VoiceBargeInTest {
    private lateinit var speech: ScriptedSpeech
    private lateinit var chat: VoiceControllerTest.RecordingChat
    private lateinit var voice: VoiceController
    private var seq = 0L
    private var now = 1_000_000L

    @BeforeEach
    fun setUp() {
        speech = ScriptedSpeech(async = false, autoFinish = false)
        chat = VoiceControllerTest.RecordingChat()
        voice = VoiceController(speech.input, speech.output, chat, watch = speech.watch, clock = { now })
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
    fun `the status line heard by the background mic is never sent`() {
        asked("run the tests")
        assertTrue("echo: ${VoiceStateMachine.SAY_HEARD}" in speech.log)
        assertEquals(listOf("run the tests"), chat.sent)
        assertEquals(VoicePhase.THINKING, state.phase)
        assertTrue(speech.input.listening)
    }

    @Test
    fun `still-working lines go on while the mic listens along, and don't stop it`() {
        val timers = mutableListOf<() -> Unit>()
        voice = VoiceController(speech.input, speech.output, chat, timer = { _, b -> timers += b }, watch = speech.watch,
            clock = { now })
        asked("run the tests")
        timers.removeAt(timers.lastIndex).invoke()
        assertEquals(listOf(VoiceStateMachine.SAY_HEARD, "Still working."), speech.output.statuses)
        assertTrue(speech.input.listening)
        speech.input.say("also check the logs")  // the user talks over the status line
        assertEquals(listOf("run the tests", "also check the logs"), chat.sent)
    }

    @Test
    fun `no status line over the user talking along`() {
        val l = object : SpeechIn {
            var listener: SpeechIn.Listener? = null
            override fun start(listener: SpeechIn.Listener) { this.listener = listener }
            override fun finish() {}
            override fun cancel() { listener = null }
        }
        voice = VoiceController(l, speech.output, chat, watch = speech.watch, clock = { now })
        voice.input(VoiceInput.MicTapped)
        l.listener!!.onFinal("first")
        now += 10_000  // the status line long over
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
        now += VoiceController.BARGE_IN_GRACE_MS + 1  // past the start of its voice, where its own echo leaks
    }

    @Test
    fun `while Claude talks the recognizer is off and the watcher listens`() {
        claudeSaying()
        assertFalse(speech.input.listening)
        assertTrue(speech.watch.watching)
        speech.output.finish()
        assertFalse(speech.watch.watching)
        noEcho()
    }

    @Test
    fun `talking over Claude stops its voice at once and sends what was said`() {
        claudeSaying()
        speech.input.say("wait, use the other branch")
        assertFalse(speech.output.speaking)
        assertTrue(speech.log.indexOf("stop") < speech.log.lastIndexOf("heard: wait, use the other branch"))
        assertEquals(1, speech.input.bargeInStarts)
        assertEquals("wait, use the other branch", chat.sent.last())
        assertEquals(0, chat.interrupts)  // only the phone went quiet
        assertEquals(VoicePhase.THINKING, state.phase)
        assertTrue(speech.input.listening)  // and listens along again
        assertFalse(speech.watch.watching)
        noEcho()
    }

    @Test
    fun `talking over an early reply leaves Claude's turn running and says nothing more of it`() {
        asked("check the build")
        voice.onPartial(ChatPartial(1, "<spoken>The build is green so far.</spoken> Details"))
        assertTrue(speech.output.speaking)
        now += VoiceController.BARGE_IN_GRACE_MS + 1
        speech.input.say("great, deploy it")
        assertEquals(listOf("check the build", "great, deploy it"), chat.sent)
        voice.onEvents(listOf(reply("<spoken>The build is green so far.</spoken> Details."), end()))
        assertEquals(listOf("The build is green so far."), speech.output.spoken)
        assertEquals(1, state.awaiting)  // the deploy message's reply is still to come
        assertEquals(0, chat.interrupts)
    }

    @Test
    fun `talking over a reply Claude gave by itself works the same`() {
        voice.input(VoiceInput.MicTapped)
        voice.onEvents(listOf(reply("<spoken>The tests finished: all pass.</spoken>"),
            ChatEvent.TurnEnd(++seq, 0.0, true, false, null, woke = true)))
        assertTrue(speech.output.speaking)
        now += VoiceController.BARGE_IN_GRACE_MS + 1
        speech.input.say("thanks, now push")
        assertFalse(speech.output.speaking)
        assertEquals(listOf("thanks, now push"), chat.sent)
    }

    @Test
    fun `the phone's own words caught after the cut are not sent`() {
        claudeSaying("Here is a long answer about the build.")
        speech.input.say("about the build")  // what leaked through: the reply's tail
        assertEquals(listOf("tell me"), chat.sent)
        assertEquals(VoicePhase.LISTENING, state.phase)  // open mic, ready for the user
    }

    @Test
    fun `one word the reply never said is the user's`() {
        claudeSaying("Here is a long answer about the build.")
        speech.input.say("stop")
        assertFalse(speech.output.speaking)
        assertEquals("stop", chat.sent.last())
    }

    @Test
    fun `the first word of the reply leaking into the mic is not the user's`() {
        for ((reply, leaked) in listOf(
            "Yes. Everything from our sessions is merged into main." to "yes",
            "Sorry. Short version: it works." to "sorry",
        )) {
            setUp()
            claudeSaying(reply)
            speech.input.say(leaked)
            assertEquals(listOf("tell me"), chat.sent, leaked)
            assertEquals(VoicePhase.LISTENING, state.phase, leaked)  // ready for the user, nothing sent
        }
    }

    @Test
    fun `voice in the first second of an utterance does not cut it off`() {
        asked()
        voice.onEvents(listOf(reply("<spoken>Here is a long answer about the build.</spoken>"), end()))
        now += VoiceController.BARGE_IN_GRACE_MS - 1
        speech.input.say("stop")  // the watcher fires, but too soon after the voice began
        assertTrue(speech.output.speaking)
        assertEquals(listOf("tell me"), chat.sent)
        assertTrue(speech.watch.watching, "watching again, so a later interruption still works")
        now += 2
        speech.input.say("wait, change of plan")
        assertFalse(speech.output.speaking)
        assertEquals("wait, change of plan", chat.sent.last())
    }

    @Test
    fun `a different sentence over Claude's voice cuts in`() {
        claudeSaying("Yes. Everything from our sessions is merged into main.")
        speech.input.say("wait, change of plan")
        assertFalse(speech.output.speaking)
        assertEquals("wait, change of plan", chat.sent.last())
    }

    @Test
    fun `long after the voice ended its words are the user's again`() {
        claudeSaying("Here is a long answer about the build.")
        speech.output.finish()
        now += 10_000
        speech.input.say("about the build")
        assertEquals("about the build", chat.sent.last())
    }

    @Test
    fun `with hold to talk nothing watches Claude's voice`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("tell me")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), reply("<spoken>Answer.</spoken>"), end()))
        assertTrue(speech.output.speaking)
        assertFalse(speech.watch.watching)
        speech.input.say("hello")  // nobody is listening: heard at the next press
        assertTrue(speech.output.speaking)
        assertEquals(listOf("tell me"), chat.sent)
    }

    @Test
    fun `answering over the question`() {
        asked("delete the branch")
        voice.onEvents(listOf(ChatEvent.Permission(++seq, 0.0, "00000000000000d1", "Bash", "Bash: git", "git")))
        assertTrue(speech.watch.watching)
        now += VoiceController.BARGE_IN_GRACE_MS + 1
        speech.input.say("no")
        assertFalse(speech.output.speaking)
        assertEquals(listOf("00000000000000d1 false"), chat.answers)
    }

    @Test
    fun `the echo of the question is not taken for an answer`() {
        asked("delete the branch")
        voice.onEvents(listOf(ChatEvent.Permission(++seq, 0.0, "00000000000000d2", "Bash", "Bash: git", "git")))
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
        assertFalse(speech.watch.watching)
        assertFalse(speech.input.listening)
        assertEquals(VoicePhase.IDLE, state.phase)
    }

    @Test
    fun `closing speak mode stops the watcher`() {
        claudeSaying()
        voice.close()
        assertFalse(speech.watch.watching)
    }
}
