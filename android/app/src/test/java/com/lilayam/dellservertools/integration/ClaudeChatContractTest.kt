package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatSendFailure
import com.lilayam.dellservertools.core.claude.ChatSync
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ChatUploader
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.PermissionMode
import com.lilayam.dellservertools.core.claude.RunStatus
import com.lilayam.dellservertools.core.claude.SpecApproval
import com.lilayam.dellservertools.core.claude.SpecSections
import com.lilayam.dellservertools.core.claude.chatApi
import com.lilayam.dellservertools.core.voice.VoiceChat
import com.lilayam.dellservertools.core.voice.VoiceController
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.testing.ScriptedSpeech
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The app's chat code against the real agent (not the fake), so both sides of linux-agent/API.md stay in step. */
class ClaudeChatContractTest {
    private lateinit var agent: RealAgent
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class MemoryCache : ChatCache {
        override fun load(key: String): CachedChat? = null
        override fun save(key: String, chat: CachedChat) {}
    }

    @BeforeEach
    fun setUp() {
        agent = RealAgent()
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        if (::agent.isInitialized) agent.close()
    }

    private fun waitFor(what: String, ms: Long = 20_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(25)
        }
    }

    private fun chat(): String {
        val c = agent.client
        assertTrue(c.info().hasChat)
        assertEquals(ClaudeMode.IN_APP, c.setMode("myproject", ClaudeMode.IN_APP).status.mode)
        return c.startChat("myproject").id
    }

    @Test
    fun `a message of 100 000 characters at the worst escaping reaches Claude whole, and one more is refused`() {
        val c = agent.client
        val id = chat()
        val sync = ChatSync(c.chatApi(), id, MemoryCache(), waitSeconds = 5)
        sync.start(scope)
        val long = "\uD83D\uDE00".repeat(100_000)  // 12 bytes each as JSON \uXXXX escapes: over a megabyte
        sync.enqueue(long, voice = false)
        waitFor("the long message to be answered") { sync.state.value.events.any { it is ChatEvent.Assistant } }
        val user = sync.state.value.events.filterIsInstance<ChatEvent.User>().single()
        assertEquals(long, user.text)
        assertTrue(sync.state.value.outgoing.none { it.failed })
        val tooLong = assertThrows<ClaudeApiException> { c.sendMessage(id, "toolongmsg1", long + "x", false, emptyList()) }
        assertEquals(400 to "bad_request", tooLong.httpStatus to tooLong.code)
        assertEquals(ChatSendFailure.TOO_LONG, ChatSendFailure.reason(tooLong))
    }

    @Test
    fun `Home and a quick question against the real agent`() {
        val c = agent.client
        assertTrue(c.info().hasAssistant && c.info().hasQuickQuestion)
        assertEquals(null, c.assistant().error)
        assertEquals(null, c.assistant().connectionsError)
        val home = c.startChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last)
        assertEquals(home.id, c.startChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last).id)
        val quick = c.startChat(ClaudeAssistant.QUICK_FOLDER, ChatTarget.New)
        for (chat in listOf(home, quick)) {
            val sync = ChatSync(c.chatApi(), chat.id, MemoryCache(), waitSeconds = 5)
            sync.start(scope)
            sync.enqueue("hello there", voice = false)
            waitFor("the reply") { sync.state.value.events.any { it is ChatEvent.Assistant && "hello there" in it.text } }
        }
    }

    @Test
    fun `a spec is approved and built by the real agent`() {
        val c = agent.client
        assertTrue(c.info().hasRuns)
        val listed = c.specs().single()
        assertEquals("buildme" to "Dark mode", listed.folder to listed.title)
        val spec = c.spec(listed.folder, listed.spec)
        assertEquals(listOf("Dark mode", "Goal"), SpecSections.split(spec.text).map { it.title })
        assertEquals("not_approved", assertThrows<ClaudeApiException> { c.startRun(spec.folder, spec.spec) }.code)
        assertEquals(SpecApproval.APPROVED, c.approveSpec(spec).approval)
        val id = c.startRun(spec.folder, spec.spec).id
        waitFor("the question") { c.run(id, 0).run.asks.isNotEmpty() }
        assertEquals(id, c.sessionsState().first { it.needsYou }.run)
        val asking = c.run(id, 0).run
        assertEquals(PermissionMode.ACCEPT_EDITS, asking.mode)
        assertEquals(0 to 3, asking.done to asking.total)
        c.answerRun(id, asking.asks.single().id, true)
        waitFor("the end") { !c.run(id, 0).run.active }
        val page = c.run(id, 0)
        assertEquals(RunStatus.DONE, page.run.status)
        assertEquals(listOf(true, true, true), page.run.steps.map { it.done })
        assertTrue(page.run.tokensRead > 0 && page.events.any { it.type == "assistant" })
        assertEquals(id, c.runs().single().id)
    }

    @Test
    fun `speak mode against the real agent - Claude gets the exact words and the phone says the exact spoken part`() {
        val c = agent.client
        val id = chat()
        val sync = ChatSync(c.chatApi(), id, MemoryCache(), waitSeconds = 5)
        val speech = ScriptedSpeech()
        val voice = VoiceController(speech.input, speech.output, object : VoiceChat {
            override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
            override fun interrupt() = c.interrupt(id)
            override fun answer(id: String, allow: Boolean) = c.answerPermission(sync.chatId, id, allow)
        })
        sync.onEvents = voice::onEvents
        sync.start(scope)
        try {
            voice.input(VoiceInput.MicPressed)
            speech.input.say("Hi, hello, can you hear me?")
            voice.input(VoiceInput.MicReleased)
            waitFor("the spoken reply") { speech.output.spoken.isNotEmpty() }
            assertEquals(listOf("Hi, hello, can you hear me?" to true), agent.claudeHeard())
            assertEquals(listOf("Yes, I can hear you."), speech.output.spoken)

            voice.input(VoiceInput.MicPressed)
            speech.input.say("permission please")
            voice.input(VoiceInput.MicReleased)
            waitFor("the question") { speech.output.spoken.size == 2 }
            assertEquals("Claude wants to run a command. Allow it? Say yes or no.", speech.output.spoken[1])
            speech.input.say("yes")
            waitFor("the reply after allowing") { speech.output.spoken.size == 3 }
            assertEquals("Done, I ran the command.", speech.output.spoken[2])
            assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
        } finally {
            voice.close()
            sync.stop()
            speech.close()
        }
    }

    @Test
    fun `typed and voice messages alternate in one chat`() {
        val c = agent.client
        val id = chat()
        c.sendMessage(id, "msg-typed-1", "first typed", voice = false)
        c.sendMessage(id, "msg-voice-1", "then spoken", voice = true)
        waitFor("two turns") { c.events(id, 0, 0).events.count { it is ChatEvent.TurnEnd } == 2 }
        assertEquals(listOf("first typed" to false, "then spoken" to true), agent.claudeHeard())
        val replies = c.events(id, 0, 0).events.filterIsInstance<ChatEvent.Assistant>().map { it.text }
        assertEquals(listOf("You said: first typed", "<spoken>Yes, I can hear you.</spoken> You said: then spoken"), replies)
    }

    @Test
    fun `an image uploads, reaches Claude, and a shared file downloads`() {
        val c = agent.client
        val id = chat()
        // A 1x1 PNG.
        val png = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")
        val f = ChatUploader(c::uploadChunk, chunkSize = 40, sleep = {})
            .upload(id, "dot.png", png.size.toLong(), { off -> png.inputStream().apply { skip(off) } })
        assertEquals("image/png", f.mime)
        c.sendMessage(id, "msg-image-1", "what is this", voice = false, files = listOf(f.fileId))
        waitFor("the reply") { c.events(id, 0, 0).events.any { it is ChatEvent.TurnEnd } }
        assertTrue(c.events(id, 0, 0).events.filterIsInstance<ChatEvent.Assistant>().single().text.endsWith("(1 image)"))

        c.sendMessage(id, "msg-share-1", "share it", voice = false)
        waitFor("the file") { c.events(id, 0, 0).events.any { it is ChatEvent.FileShared } }
        val shared = c.events(id, 0, 0).events.filterIsInstance<ChatEvent.FileShared>().single()
        val out = ByteArrayOutputStream()
        c.download(id, shared.file.fileId, out)
        assertEquals("fake report\n", out.toString())
        val rest = ByteArrayOutputStream()
        c.download(id, shared.file.fileId, rest, from = 5)
        assertEquals("report\n", rest.toString())
    }

    @Test
    fun `the permission mode reaches the real agent and Claude starts in it`() {
        val c = agent.client
        val id = chat()
        assertTrue(c.info().hasPermissionMode)
        c.setPermissionMode(id, PermissionMode.PLAN)
        waitFor("the mode event") { c.events(id, 0, 0).events.any { it is ChatEvent.ModeChanged } }
        assertEquals(PermissionMode.PLAN, c.events(id, 0, 0).chat?.permissionMode)
        c.sendMessage(id, "msg-mode-1", "hello", voice = false)
        waitFor("the turn") { c.events(id, 0, 0).events.any { it is ChatEvent.TurnEnd } }
        // Live switch while Claude runs: no restart, and the agent reports the mode Claude is in.
        c.setPermissionMode(id, PermissionMode.ACCEPT_EDITS)
        waitFor("the live switch") {
            c.events(id, 0, 0).events.filterIsInstance<ChatEvent.ModeChanged>().lastOrNull()?.mode == "acceptEdits"
        }
        assertEquals(PermissionMode.ACCEPT_EDITS, c.events(id, 0, 0).chat?.permissionMode)
    }

    @Test
    fun `sessions run next to Remote Control, switch by id and archive on the real agent`() {
        val c = agent.client
        assertTrue(c.info().hasSessions)
        // No mode switch: the folder stays in Remote Control mode.
        val first = c.startChat("myproject").id
        c.sendMessage(first, "msg-session-1", "first session", voice = false)
        waitFor("the turn") { c.events(first, 0, 0).events.any { it is ChatEvent.TurnEnd } }
        val second = c.startChat("myproject", ChatTarget.New).id
        assertTrue(first != second)
        assertEquals(second, c.startChat("myproject").id)
        assertEquals(first, c.startChat("myproject", ChatTarget.Chat(first)).id)
        assertEquals(first, c.startChat("myproject").id)
        val listed = c.sessions("myproject")
        val mine = listed.first { it.chat == first }
        assertEquals("first session", mine.title)
        assertEquals(setOf(first, second), listed.mapNotNull { it.chat }.toSet())
        c.archiveSession("myproject", mine.session, archived = true)
        assertTrue(c.sessions("myproject").none { it.session == mine.session })
        assertEquals(listOf(mine.session), c.sessions("myproject", archived = true).map { it.session })
        // Opening it again by its conversation brings it back, in the same chat.
        assertEquals(first, c.startChat("myproject", ChatTarget.Session(mine.session)).id)
        assertTrue(c.sessions("myproject").any { it.session == mine.session })
    }

    @Test
    fun `reactions on the real agent - 👍 answers Claude with the quoted message, a heart waits for the next message`() {
        val c = agent.client
        val id = chat()
        assertTrue(c.info().hasReactions)
        c.sendMessage(id, "msg-react-1", "should I deploy", voice = false)
        waitFor("the reply") { c.events(id, 0, 0).events.any { it is ChatEvent.TurnEnd } }
        val reply = c.events(id, 0, 0).events.filterIsInstance<ChatEvent.Assistant>().single()
        assertTrue(c.react(id, reply.seq, "👍"))
        waitFor("the answer turn") { c.events(id, 0, 0).events.count { it is ChatEvent.TurnEnd } == 2 }
        val answer = c.events(id, 0, 0).events.filterIsInstance<ChatEvent.User>().last()
        assertEquals("👍", answer.emoji)
        assertEquals("[Reaction] 👍 on your message: \"You said: should I deploy\"" to false, agent.claudeHeard().last())

        val second = c.events(id, 0, 0).events.filterIsInstance<ChatEvent.Assistant>().last()
        assertEquals(false, c.react(id, second.seq, "❤️"))
        c.sendMessage(id, "msg-react-2", "next", voice = false)
        waitFor("the third turn") { c.events(id, 0, 0).events.count { it is ChatEvent.TurnEnd } == 3 }
        assertTrue(agent.claudeHeard().last().first.startsWith("[Reactions since your last turn: ❤️ on "))
    }
}
