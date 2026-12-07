package com.lilayam.dellservertools.core.voice

import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatPartial
import com.lilayam.dellservertools.testing.ScriptedSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Helper news through the controller: the chat's events (woke turns) become [VoiceInput.Unprompted], and the
 * answer to the user's own message is said before it, whatever order things stream in.
 */
class VoiceNewsControllerTest {
    private lateinit var speech: ScriptedSpeech
    private lateinit var chat: VoiceControllerTest.RecordingChat
    private lateinit var voice: VoiceController
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private var name = ""
    private var seq = 0L
    private var partialN = 0

    @BeforeEach
    fun setUp() {
        speech = ScriptedSpeech(async = false, autoFinish = false)
        chat = VoiceControllerTest.RecordingChat()
        voice = VoiceController(speech.input, speech.output, chat, timer = { ms, block -> timers += ms to block },
            callName = { name })
    }

    private fun user(id: String) = ChatEvent.User(++seq, 0.0, id, "", true, emptyList())
    private fun assistant(text: String) = ChatEvent.Assistant(++seq, 0.0, text)
    private fun end(ok: Boolean = true, interrupted: Boolean = false, error: String? = null) =
        ChatEvent.TurnEnd(++seq, 0.0, ok, interrupted, error)
    private fun woke() = ChatEvent.TurnEnd(++seq, 0.0, true, false, null, woke = true)
    private fun typing(text: String?) = voice.onPartial(text?.let { ChatPartial(++partialN, it) })

    /** The user says [words] (hold to talk) and the agent logs the message. */
    private fun asked(words: String = "and the docs?") {
        voice.input(VoiceInput.MicPressed)
        speech.input.say(words)
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg${chat.sent.size}")))
    }

    /** Claude is busy with a turn of its own (a helper finished) when the user's message comes in. */
    private fun askedDuringWokeTurn(words: String = "and the docs?") {
        typing("<spoken>The build you asked for")  // streaming: nothing of ours is open
        asked(words)
    }

    @Test
    fun `news from a woke turn that arrives while a message is awaited comes after its reply`() {
        askedDuringWokeTurn()
        voice.onEvents(listOf(assistant("<spoken>The build you asked for is done.</spoken>"), woke()))
        typing(null)
        assertEquals(emptyList<String>(), speech.output.spoken)
        voice.onEvents(listOf(assistant("<spoken>The docs are fine.</spoken>"), end()))
        assertEquals(listOf("The docs are fine."), speech.output.spoken)
        speech.output.finish()
        assertEquals(listOf("The docs are fine.", "By the way, The build you asked for is done."), speech.output.spoken)
        assertTrue(speech.echoRisks.isEmpty())
    }

    @Test
    fun `claude answering the message inside the woke turn never drops that answer`() {
        askedDuringWokeTurn()
        // One streamed turn answers both: the woke turn's end carries the user's answer too.
        voice.onEvents(listOf(
            assistant("<spoken>The build is done, and the docs are fine.</spoken>"), woke(),
        ))
        typing(null)
        // The message's own turn then ends with nothing more to say.
        voice.onEvents(listOf(end()))
        assertEquals(listOf("By the way, The build is done, and the docs are fine."), speech.output.spoken)
    }

    @Test
    fun `two news items are said in order, one after another`() {
        voice.onEvents(listOf(assistant("<spoken>First helper done.</spoken>"), woke()))
        voice.onEvents(listOf(assistant("<spoken>Second helper done.</spoken>"), woke()))  // while the first is said
        assertEquals(listOf("By the way, First helper done."), speech.output.spoken)
        speech.output.finish()
        assertEquals(listOf("By the way, First helper done.", "Also, Second helper done."), speech.output.spoken)
    }

    @Test
    fun `two news items that waited while the user talked are kept in order`() {
        voice.input(VoiceInput.MicPressed)
        voice.onEvents(listOf(assistant("<spoken>First helper done.</spoken>"), woke()))
        voice.onEvents(listOf(assistant("<spoken>Second helper done.</spoken>"), woke()))
        assertTrue(speech.output.spoken.isEmpty())
        speech.input.say("hello")
        voice.input(VoiceInput.MicReleased)
        voice.onEvents(listOf(user("msg1")))
        assertTrue(speech.output.spoken.isEmpty())
        voice.onEvents(listOf(assistant("<spoken>Hi.</spoken>"), end()))
        speech.output.finish()
        assertEquals(listOf("Hi.", "By the way, First helper done. Also, Second helper done."), speech.output.spoken)
    }

    @Test
    fun `the name set is spoken in the lead-in, empty is not`() {
        name = "Sam"
        voice.onEvents(listOf(assistant("<spoken>The tests pass.</spoken>"), woke()))
        assertEquals(listOf("Hey Sam, by the way, The tests pass."), speech.output.spoken)
        speech.output.finish()
        name = ""
        voice.onEvents(listOf(assistant("<spoken>The docs are done.</spoken>"), woke()))
        assertEquals("By the way, The docs are done.", speech.output.spoken.last())
    }

    @Test
    fun `a very slow reply lets waiting news go first after the limit, and the reply still follows it`() {
        asked()
        voice.onEvents(listOf(assistant("<spoken>Helper done.</spoken>"), woke()))
        val overdue = timers.single { it.first == VoiceController.NEWS_WAIT_MS }
        assertTrue(speech.output.spoken.isEmpty())
        overdue.second()
        assertEquals(listOf("By the way, Helper done."), speech.output.spoken)
        // The reply arrives while the news is said: never cuts it off, said right after it.
        voice.onEvents(listOf(assistant("<spoken>The docs are fine.</spoken>"), end()))
        assertTrue(speech.output.speaking)
        assertEquals(listOf("By the way, Helper done."), speech.output.spoken)
        speech.output.finish()
        assertEquals(listOf("By the way, Helper done.", "The docs are fine."), speech.output.spoken)
    }

    @Test
    fun `the limit never talks over the user`() {
        asked()
        voice.onEvents(listOf(assistant("<spoken>Helper done.</spoken>"), woke()))
        voice.input(VoiceInput.MicPressed)
        timers.single { it.first == VoiceController.NEWS_WAIT_MS }.second()
        assertTrue(speech.output.spoken.isEmpty())
        assertTrue(speech.echoRisks.isEmpty())
        // Tried again later.
        assertEquals(2, timers.count { it.first == VoiceController.NEWS_WAIT_MS })
    }

    @Test
    fun `a failed turn says it failed, then the waiting news`() {
        asked()
        voice.onEvents(listOf(assistant("<spoken>Helper done.</spoken>"), woke()))
        voice.onEvents(listOf(end(ok = false, error = "boom")))
        speech.output.finish()
        assertEquals(listOf(VoiceStateMachine.SAY_FAILED, "By the way, Helper done."), speech.output.spoken)
    }

    @Test
    fun `stop keeps the news of helpers that keep running`() {
        asked()
        voice.onEvents(listOf(assistant("<spoken>Helper done.</spoken>"), woke()))
        voice.input(VoiceInput.StopWork)
        assertEquals(1, chat.interrupts)
        assertEquals(listOf("By the way, Helper done."), speech.output.spoken)
        voice.onEvents(listOf(end(interrupted = true)))
        assertEquals(1, speech.output.spoken.size)
    }

    @Test
    fun `a permission question comes between the reply and the news and is never answered by the phone's own voice`() {
        asked()
        voice.onEvents(listOf(assistant("<spoken>Helper done.</spoken>"), woke()))
        voice.onEvents(listOf(ChatEvent.Permission(++seq, 0.0, "p1", "Bash", "Bash: npm test", "")))
        assertTrue(speech.output.speaking)
        assertEquals("Claude wants to run a command. Allow it? Say yes or no.", speech.output.spoken.last())
        voice.input(VoiceInput.Yes)
        assertEquals(listOf("p1 true"), chat.answers)
        voice.onEvents(listOf(assistant("<spoken>The docs are fine.</spoken>"), end()))
        speech.output.finish()
        assertEquals("By the way, Helper done.", speech.output.spoken.last())
        assertTrue(speech.echoRisks.isEmpty())
    }

    @Test
    fun `hands-free the mic stays shut while news is said and opens after it`() {
        voice.input(VoiceInput.MicTapped)
        voice.onEvents(listOf(assistant("<spoken>Helper done.</spoken>"), woke()))
        assertEquals(listOf("By the way, Helper done."), speech.output.spoken)
        assertTrue(!speech.input.listening)
        speech.output.finish()
        assertTrue(speech.input.listening)
        assertTrue(speech.echoRisks.isEmpty())
    }
}
