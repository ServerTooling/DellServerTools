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
    private var partialN = 0
    private fun typing(text: String?) = voice.onPartial(text?.let { ChatPartial(++partialN, it) })
    private fun woke() = ChatEvent.TurnEnd(++seq, 0.0, true, false, null, woke = true)

    /** Hold to talk: [words] went to Claude as msg1 and the agent logged it. */
    private fun asked(words: String = "run the tests") {
        voice.input(VoiceInput.MicPressed)
        speech.input.say(words)
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg${chat.sent.size}")))
    }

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
        assertTrue(speech.output.speaking)
        val starts = speech.input.starts
        speech.output.finish()
        assertEquals(VoicePhase.LISTENING, state().phase)
        assertEquals(starts + 1, speech.input.starts)
        speech.input.say("second question")
        assertEquals(listOf("first question", "second question"), chat.sent)
        assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
        // While Claude worked the mic listened along (hearing only its own status line, which isn't sent), and closed
        // for the reply.
        assertEquals(listOf("listen", "heard: first question", "listen", "echo: ${VoiceStateMachine.SAY_HEARD}", "listen", "cancel",
            "speak: First answer.", "spoke", "listen", "heard: second question", "listen", "echo: ${VoiceStateMachine.SAY_HEARD}", "listen"),
            speech.log)
    }

    @Test
    fun `the mic opens the moment the voice finishes, and waits a moment only after cutting it off`() {
        val gaps = mutableListOf<Pair<Long, () -> Unit>>()
        voice = VoiceController(speech.input, speech.output, chat, later = { ms, block -> gaps += ms to block })
        voice.input(VoiceInput.MicTapped)
        assertEquals(1, speech.input.starts)  // nothing was speaking: no gap
        speech.input.say("first question")
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>First answer.</spoken>"), end()))
        speech.output.finish()
        assertEquals(2, speech.input.starts)  // straight after the reply, so the first words aren't lost
        assertTrue(gaps.isEmpty())
        speech.input.say("second question")
        voice.onEvents(listOf(user("msg2"), assistant("<spoken>Second answer.</spoken>"), end()))
        voice.input(VoiceInput.CutIn)
        assertEquals(2, speech.input.starts)  // cut off: the speaker gets a moment to go quiet first
        assertEquals(listOf(VoiceController.MIC_GAP_MS), gaps.map { it.first })
        gaps.single().second()
        assertEquals(3, speech.input.starts)
        assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
    }

    @Test
    fun `the mic opens the moment the voice finishes, and waits a moment only after cutting it off`() {
        val gaps = mutableListOf<Pair<Long, () -> Unit>>()
        voice = VoiceController(speech.input, speech.output, chat, later = { ms, block -> gaps += ms to block })
        voice.input(VoiceInput.MicTapped)
        assertEquals(1, speech.input.starts)  // nothing was speaking: no gap
        speech.input.say("first question")
        voice.onEvents(listOf(user("msg1"), assistant("<spoken>First answer.</spoken>"), end()))
        speech.output.finish()
        assertEquals(2, speech.input.starts)  // straight after the reply, so the first words aren't lost
        assertTrue(gaps.isEmpty())
        speech.input.say("second question")
        voice.onEvents(listOf(user("msg2"), assistant("<spoken>Second answer.</spoken>"), end()))
        voice.input(VoiceInput.CutIn)
        assertEquals(2, speech.input.starts)  // cut off: the speaker gets a moment to go quiet first
        assertEquals(listOf(VoiceController.MIC_GAP_MS), gaps.map { it.first })
        gaps.single().second()
        assertEquals(3, speech.input.starts)
        assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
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
        val starts = speech.input.starts
        voice.close()
        assertTrue(speech.log.last() == "stop")
        assertFalse(speech.watch.watching)
        speech.output.finish()  // a late "done" from the engine starts nothing
        assertEquals(starts, speech.input.starts)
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

    // ---------------------------------------------------------------- speaking early

    @Test
    fun `the spoken part is said the moment its closing tag streams in, while the details still come`() {
        asked()
        typing("<spoken>The tests")
        typing("<spoken>The tests pass, all")
        assertTrue(speech.output.spoken.isEmpty(), "said before the spoken part was complete")
        typing("<spoken>The tests pass, all twelve.</spoken> Details: ")
        assertEquals(listOf("The tests pass, all twelve."), speech.output.spoken)
        assertEquals(VoicePhase.SPEAKING, state().phase)
        typing("<spoken>The tests pass, all twelve.</spoken> Details: unit 8, integration 4.")
        speech.output.finish()
        assertEquals(VoicePhase.THINKING, state().phase)  // the turn is still running
        voice.onEvents(listOf(assistant("<spoken>The tests pass, all twelve.</spoken> Details: unit 8, integration 4."), end()))
        typing(null)
        assertEquals(listOf("The tests pass, all twelve."), speech.output.spoken, "said twice")
        assertEquals(VoicePhase.IDLE, state().phase)
        assertEquals(0, state().awaiting)
    }

    @Test
    fun `a finished block with the spoken part is said before the tools after it run`() {
        asked()
        voice.onEvents(listOf(assistant("<spoken>I'll run them now.</spoken> Starting with the unit tests."),
            ChatEvent.Tool(++seq, 0.0, "t1", "Bash", "Bash: npm test")))
        assertEquals(listOf("I'll run them now."), speech.output.spoken)
        speech.output.finish()
        voice.onEvents(listOf(assistant("All 12 pass."), end()))
        assertEquals(listOf("I'll run them now."), speech.output.spoken)
    }

    @Test
    fun `a final spoken part that reads differently from the early one is not said again`() {
        asked()
        typing("<spoken>Done.</spoken> More")
        speech.output.finish()
        voice.onEvents(listOf(assistant("<spoken>Done, with one warning.</spoken> More"), end()))
        assertEquals(listOf("Done."), speech.output.spoken)
    }

    @Test
    fun `a reply with no spoken tag is still said at the turn's end`() {
        asked()
        typing("I updated two files. See main.kt")
        assertTrue(speech.output.spoken.isEmpty())
        voice.onEvents(listOf(assistant("I updated two files. See main.kt and the docs."), end()))
        assertEquals(listOf("I updated two files. See main.kt and the docs."), speech.output.spoken)
    }

    @Test
    fun `a spoken part that completes while the user talks waits for them`() {
        asked()
        voice.input(VoiceInput.MicPressed)  // adding something while Claude works
        typing("<spoken>Here it is.</spoken> det")
        assertTrue(speech.output.spoken.isEmpty(), "spoke over the user")
        assertFalse(speech.log.contains("cancel"), "cut the user off")
        speech.input.say("and the docs too")
        voice.input(VoiceInput.MicReleased)
        assertEquals(listOf("Here it is."), speech.output.spoken)
        speech.output.finish()
        voice.onEvents(listOf(user("msg2"), assistant("<spoken>Here it is.</spoken> details"), end()))
        assertEquals(listOf("Here it is."), speech.output.spoken)  // the first turn's end says nothing more
        typing("<spoken>Docs too.</spoken>")
        assertEquals(listOf("Here it is.", "Docs too."), speech.output.spoken)
    }

    @Test
    fun `stop after an early reply silences it and nothing more is said`() {
        asked()
        typing("<spoken>Working on it now.</spoken> det")
        assertTrue(speech.output.speaking)
        voice.input(VoiceInput.StopWork)
        assertFalse(speech.output.speaking)
        assertEquals(1, chat.interrupts)
        voice.onEvents(listOf(end(ok = false, interrupted = true)))
        typing(null)
        assertEquals(listOf("Working on it now."), speech.output.spoken)
        assertEquals(VoicePhase.IDLE, state().phase)
        assertEquals(0, state().awaiting)
        assertFalse(state().earlySaid)
    }

    @Test
    fun `no still-working lines after the reply was said early, and a failed end stays quiet`() {
        val timers = mutableListOf<() -> Unit>()
        voice = VoiceController(speech.input, speech.output, chat, timer = { _, block -> timers += block })
        asked()
        val before = timers.size
        typing("<spoken>Found it.</spoken> det")
        speech.output.finish()
        assertEquals(VoicePhase.THINKING, state().phase)
        timers.forEach { it() }
        assertEquals(before, timers.size, "a still-working timer was set after the reply")
        assertEquals(listOf(VoiceStateMachine.SAY_HEARD), speech.output.statuses)
        voice.onEvents(listOf(end(ok = false, error = "boom")))
        assertEquals(listOf("Found it."), speech.output.spoken)
    }

    @Test
    fun `a woke turn is said early too, and not again at its end`() {
        asked("run the tests")
        voice.onEvents(listOf(assistant("<spoken>Started in the background.</spoken>"), end()))
        speech.output.finish()
        typing("<spoken>The tests finished: all pass.</spoken> det")
        assertEquals("The tests finished: all pass.", speech.output.spoken.last())
        speech.output.finish()
        voice.onEvents(listOf(assistant("<spoken>The tests finished: all pass.</spoken> det"), woke()))
        typing(null)
        assertEquals(listOf("Started in the background.", "The tests finished: all pass."), speech.output.spoken)
        assertEquals(VoicePhase.IDLE, state().phase)
    }

    @Test
    fun `a message sent while a woke turn streams never takes that turn's words as its reply`() {
        asked("start the tests")
        voice.onEvents(listOf(assistant("<spoken>Started.</spoken>"), end()))
        speech.output.finish()
        typing("The tests")  // Claude reports by itself...
        voice.input(VoiceInput.MicPressed)
        speech.input.say("and the docs?")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg2")))  // ...when this message comes in
        typing("<spoken>The tests pass.</spoken>")
        assertEquals(listOf("Started."), speech.output.spoken, "the woke turn's words taken as the reply")
        voice.onEvents(listOf(assistant("<spoken>The tests pass.</spoken>"), woke()))
        typing(null)
        assertEquals(listOf("Started.", "The tests pass."), speech.output.spoken)
        speech.output.finish()
        assertEquals(VoicePhase.THINKING, state().phase)  // still waiting for the docs answer
        typing("<spoken>Docs done.</spoken> det")
        assertEquals(listOf("Started.", "The tests pass.", "Docs done."), speech.output.spoken)
        speech.output.finish()
        voice.onEvents(listOf(assistant("<spoken>Docs done.</spoken> det"), end()))
        assertEquals(3, speech.output.spoken.size)
        assertEquals(VoicePhase.IDLE, state().phase)
    }

    @Test
    fun `words said early that turn out to be a woke turn's leave the waiting reply to come`() {
        asked("and the docs?")
        // The woke turn had started, unseen, just before the message: its words came in as if they were the reply.
        typing("<spoken>The tests pass.</spoken>")
        speech.output.finish()
        voice.onEvents(listOf(assistant("<spoken>The tests pass.</spoken>"), woke()))
        typing(null)
        assertEquals(listOf("The tests pass."), speech.output.spoken)
        assertEquals(VoicePhase.THINKING, state().phase)
        assertEquals(1, state().awaiting)
        voice.onEvents(listOf(assistant("<spoken>Docs done.</spoken>"), end()))
        assertEquals(listOf("The tests pass.", "Docs done."), speech.output.spoken)
    }
}
