package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Speak mode end to end without Android: what the recognizer hears is exactly what goes to Claude, and exactly the
 * `<spoken>` part of Claude's reply is what the phone says, with the mic never open while it talks.
 */
class VoiceControllerTest {
    private lateinit var speech: ScriptedSpeech
    private lateinit var chat: RecordingChat
    private lateinit var voice: VoiceController
    private var seq = 0L

    class RecordingChat : VoiceChat {
        val sent = mutableListOf<String>()
        val answers = mutableListOf<String>()
        var interrupts = 0

        override fun sendVoice(text: String): String {
            sent += text
            return "msg${sent.size}"
        }

        override fun interrupt() {
            interrupts++
        }

        override fun answer(id: String, allow: Boolean) {
            answers += "$id $allow"
        }
    }

    @BeforeEach
    fun setUp() {
        speech = ScriptedSpeech(async = false, autoFinish = false)
        chat = RecordingChat()
        voice = VoiceController(speech.input, speech.output, chat)
    }

    private fun user(id: String, voice: Boolean = true) = ChatEvent.User(++seq, 0.0, id, "", voice, emptyList())
    private fun assistant(text: String) = ChatEvent.Assistant(++seq, 0.0, text)
    private fun end(ok: Boolean = true, interrupted: Boolean = false, error: String? = null) =
        ChatEvent.TurnEnd(++seq, 0.0, ok, interrupted, error)

    private fun state() = voice.state.value

    @Test
    fun `the words heard go to Claude exactly, as a voice message`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("Hi, hello, can you hear me?")
        assertEquals(listOf("Hi, hello, can you hear me?"), chat.sent)
        assertEquals(VoicePhase.THINKING, state().phase)
        assertEquals("Hi, hello, can you hear me?", state().heard)
    }

    @Test
    fun `partial words show while the user speaks, and only the final text is sent`() {
        val seen = mutableListOf<String>()
        // A recognizer that streams words and waits for the release.
        val l = object : SpeechIn {
            var listener: SpeechIn.Listener? = null
            override fun start(listener: SpeechIn.Listener) { this.listener = listener }
            override fun finish() { listener!!.onFinal("run the tests please") }
            override fun cancel() {}
        }
        voice = VoiceController(l, speech.output, chat)
        voice.input(VoiceInput.MicPressed)
        l.listener!!.onPartial("run the")
        seen += state().heard
        l.listener!!.onPartial("run the tests")
        seen += state().heard
        assertTrue(chat.sent.isEmpty())
        voice.input(VoiceInput.MicReleased)
        assertEquals(listOf("run the", "run the tests"), seen)
        assertEquals(listOf("run the tests please"), chat.sent)
    }

    @Test
    fun `only the spoken part of the reply is said`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("Hi, hello, can you hear me?")
        voice.onEvents(listOf(user("msg1"),
            assistant("<spoken>Yes, I can hear you.</spoken> You said: Hi, hello, can you hear me?"), end()))
        assertEquals(listOf("Yes, I can hear you."), speech.output.spoken)
        assertEquals(VoicePhase.SPEAKING, state().phase)
        assertEquals("Yes, I can hear you.", state().said)
    }

    @Test
    fun `a reply without spoken tags is read as its first sentences in plain words`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("what changed")
        voice.onEvents(listOf(user("msg1"),
            assistant("I updated **two files**. See `main.kt` and [the docs](https://example.org). Then more."), end()))
        assertEquals(listOf("I updated two files. See main.kt and the docs."), speech.output.spoken)
    }

    @Test
    fun `turns the phone did not send by voice are never read aloud`() {
        voice.onEvents(listOf(user("typed-earlier", voice = false), assistant("<spoken>Old reply.</spoken>"), end(),
            user("someone-else"), assistant("<spoken>Another one.</spoken>"), end()))
        assertTrue(speech.output.spoken.isEmpty())
        assertEquals(VoicePhase.IDLE, state().phase)
    }

    @Test
    fun `hands-free keeps listening after each reply, but never while speaking`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("first question")
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>First answer.</spoken>"), end()))
        assertEquals(1, speech.input.starts)
        assertTrue(speech.output.speaking)
        speech.output.finish()
        assertEquals(VoicePhase.LISTENING, state().phase)
        assertEquals(2, speech.input.starts)
        speech.input.say("second question")
        assertEquals(listOf("first question", "second question"), chat.sent)
        assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
        assertEquals(listOf("listen", "heard: first question", "speak: First answer.", "spoke", "listen",
            "heard: second question"), speech.log)
    }

    @Test
    fun `hold to talk goes quiet after the reply`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("status")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>All good.</spoken>"), end()))
        speech.output.finish()
        assertEquals(VoicePhase.IDLE, state().phase)
        assertEquals(1, speech.input.starts)
    }

    @Test
    fun `a tap cuts Claude's voice short`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("tell me everything")
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>This is a long answer.</spoken>"), end()))
        voice.input(VoiceInput.CutIn)
        assertTrue(speech.log.contains("stop"))
        assertEquals(VoicePhase.LISTENING, state().phase)
        assertTrue(speech.echoRisks.isEmpty())
    }

    @Test
    fun `pressing the mic while Claude speaks stops the voice before listening`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("go")
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>Speaking now.</spoken>"), end()))
        voice.input(VoiceInput.MicPressed)
        val i = speech.log.indexOf("stop")
        assertTrue(i >= 0 && speech.log.lastIndexOf("listen") > i, speech.log.toString())
        assertTrue(speech.echoRisks.isEmpty())
    }

    @Test
    fun `a permission question is asked aloud and answered by saying yes`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("run the tests")
        voice.onEvents(listOf(user("msg1"), ChatEvent.Permission(++seq, 0.0, "0123456789abcdef", "Bash", "Bash: npm test", "npm test")))
        assertEquals(listOf("Claude wants to run a command. Allow it? Say yes or no."), speech.output.spoken)
        assertEquals(VoicePhase.NEEDS_OK, state().phase)
        speech.output.finish()
        speech.input.say("yes please")
        assertEquals(listOf("0123456789abcdef true"), chat.answers)
        assertEquals(VoicePhase.THINKING, state().phase)
        assertTrue(speech.echoRisks.isEmpty())
    }

    @Test
    fun `saying no denies, and anything else asks again`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("delete the branch")
        voice.onEvents(listOf(user("msg1"), ChatEvent.Permission(++seq, 0.0, "00000000000000aa", "Bash", "Bash: git", "git")))
        speech.output.finish()
        speech.input.say("what")
        assertEquals(VoiceStateMachine.SAY_YES_OR_NO, speech.output.spoken.last())
        speech.output.finish()
        speech.input.say("no")
        assertEquals(listOf("00000000000000aa false"), chat.answers)
    }

    @Test
    fun `a question already answered in the same batch is not asked`() {
        voice.onEvents(listOf(ChatEvent.Permission(++seq, 0.0, "00000000000000bb", "Bash", "s", "d"),
            ChatEvent.PermissionAnswer(++seq, 0.0, "00000000000000bb", true, false)))
        assertTrue(speech.output.spoken.isEmpty())
    }

    @Test
    fun `a question answered on the screen stops asking`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("go")
        voice.onEvents(listOf(user("msg1"), ChatEvent.Permission(++seq, 0.0, "00000000000000cc", "Edit", "s", "d")))
        voice.onEvents(listOf(ChatEvent.PermissionAnswer(++seq, 0.0, "00000000000000cc", true, false)))
        assertEquals(VoicePhase.THINKING, state().phase)
        assertTrue(speech.log.contains("stop"))
    }

    @Test
    fun `a failed turn says so, a stopped one stays quiet`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("one")
        voice.onEvents(listOf(user("msg1"), end(ok = false, error = "boom")))
        assertEquals(listOf(VoiceStateMachine.SAY_FAILED), speech.output.spoken)
        speech.output.finish()
        voice.input(VoiceInput.MicPressed)
        speech.input.say("two")
        voice.onEvents(listOf(user("msg2"), end(ok = false, interrupted = true)))
        assertEquals(1, speech.output.spoken.size)
        assertEquals(VoicePhase.IDLE, state().phase)
    }

    @Test
    fun `stop work interrupts Claude and silences everything`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("go")
        voice.input(VoiceInput.StopWork)
        assertEquals(1, chat.interrupts)
        assertEquals(VoicePhase.IDLE, state().phase)
    }

    @Test
    fun `tools Claude uses show as activity while it thinks`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("go")
        voice.onEvents(listOf(user("msg1"), ChatEvent.Tool(++seq, 0.0, "t1", "Bash", "Bash: npm test")))
        assertEquals("Bash: npm test", state().activity)
    }

    @Test
    fun `closing speak mode silences the voice and closes the mic`() {
        voice.input(VoiceInput.MicTapped)
        speech.input.say("go")
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>Talking.</spoken>"), end()))
        voice.close()
        assertTrue(speech.log.last() == "stop")
        speech.output.finish()  // a late "done" from the engine starts nothing
        assertEquals(1, speech.input.starts)
    }

    @Test
    fun `the phone says it heard the moment the words go to Claude`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("run the tests")
        assertEquals(listOf(VoiceStateMachine.SAY_HEARD), speech.output.statuses)
        assertTrue(speech.output.spoken.isEmpty())  // a status line, not a reply
    }

    @Test
    fun `while Claude works it says still working now and then, and stops once the reply comes`() {
        val timers = mutableListOf<Pair<Long, () -> Unit>>()
        voice = VoiceController(speech.input, speech.output, chat, timer = { ms, block -> timers += ms to block })
        voice.input(VoiceInput.MicPressed)
        speech.input.say("run the tests")
        assertEquals(listOf(VoiceController.FIRST_UPDATE_MS), timers.map { it.first })
        timers.last().second()
        assertEquals("Still working.", speech.output.statuses.last())
        assertEquals(VoiceController.UPDATE_EVERY_MS, timers.last().first)
        voice.onEvents(listOf(user("msg1"), ChatEvent.Tool(++seq, 0.0, "t1", "Bash", "Bash: npm test")))
        timers.last().second()
        assertEquals("Still working, running a command.", speech.output.statuses.last())
        val pending = timers.last().second
        voice.onEvents(listOf(assistant("<spoken>All pass.</spoken>"), end()))
        val said = speech.output.statuses.size
        pending()  // a timer from before the reply: ignored
        assertEquals(said, speech.output.statuses.size)
        assertEquals(listOf("All pass."), speech.output.spoken)
    }

    @Test
    fun `a status line being said stops before the mic opens`() {
        val timers = mutableListOf<() -> Unit>()
        voice = VoiceController(speech.input, speech.output, chat, timer = { _, block -> timers += block })
        voice.input(VoiceInput.MicPressed)
        speech.input.say("run the tests")
        speech.output.finishStatus()
        timers.last()()
        assertEquals("Still working.", speech.output.statusSaying)
        voice.input(VoiceInput.MicPressed)
        assertEquals(VoicePhase.LISTENING, state().phase)
        assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
    }

    @Test
    fun `when handed-off work finishes, what Claude says by itself is spoken`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("run the tests")
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>I started the tests in the background.</spoken>"), end()))
        speech.output.finish()
        assertEquals(VoicePhase.IDLE, state().phase)
        voice.onEvents(listOf(assistant("<spoken>The tests finished: all pass.</spoken>"),
            ChatEvent.TurnEnd(++seq, 0.0, true, false, null, woke = true)))
        assertEquals("The tests finished: all pass.", speech.output.spoken.last())
        speech.output.finish()
        assertEquals(VoicePhase.IDLE, state().phase)
    }

    @Test
    fun `a woke turn in between never takes the reply of a message still waiting`() {
        voice.input(VoiceInput.MicPressed)
        speech.input.say("and the docs?")
        // Claude was busy reporting a background result when this message came in: that turn ends first.
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>The tests pass.</spoken>"),
            ChatEvent.TurnEnd(++seq, 0.0, true, false, null, woke = true)))
        assertEquals(listOf("The tests pass."), speech.output.spoken)
        speech.output.finish()
        assertEquals(VoicePhase.THINKING, state().phase)  // still waiting for the docs answer
        voice.onEvents(listOf(assistant("<spoken>Docs done.</spoken>"), end()))
        assertEquals(listOf("The tests pass.", "Docs done."), speech.output.spoken)
    }
}
