package com.lilayam.dellservertools.integration

import com.lilayam.dellservertools.core.claude.ArchiveResult
import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatSync
import com.lilayam.dellservertools.core.claude.ChatUploader
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.PermissionMode
import com.lilayam.dellservertools.core.claude.SessionArchive
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.chatApi
import com.lilayam.dellservertools.core.voice.VoiceChat
import com.lilayam.dellservertools.core.voice.VoiceController
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.core.voice.VoicePhase
import com.lilayam.dellservertools.testing.FakeClaudeHost
import com.lilayam.dellservertools.testing.ScriptedSpeech
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.json.JSONObject
import com.lilayam.dellservertools.core.claude.ChatTarget
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** In-app chats over real HTTP against the fake agent and its scripted Claude, including speak mode end to end. */
class ClaudeChatIntegrationTest {
    private lateinit var agent: FakeClaudeHost
    private lateinit var client: ClaudeHostClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class MemoryCache : ChatCache {
        val saved = java.util.concurrent.ConcurrentHashMap<String, CachedChat>()
        override fun load(key: String) = saved[key]
        override fun save(key: String, chat: CachedChat) {
            saved[key] = chat
        }
    }

    @BeforeEach
    fun setUp() {
        agent = FakeClaudeHost().apply { hasChat = true }
        val secret = ClaudeSigner.newSecret()
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
        client = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        agent.close()
    }

    private fun waitFor(what: String, ms: Long = 10_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    private fun inApp(): String {
        assertEquals(ClaudeMode.IN_APP, client.setMode("myproject", ClaudeMode.IN_APP).status.mode)
        return client.startChat("myproject").id
    }

    @Test
    fun `switching modes needs a trusted folder and keeps the chat`() {
        assertTrue(client.info().hasChat)
        agent.untrust("waiting-one")
        val e = assertThrows<ClaudeApiException> { client.setMode("waiting-one", ClaudeMode.IN_APP) }
        assertEquals("not_trusted", e.code)
        assertThrows<ClaudeApiException> { client.startChat("myproject") }.also { assertEquals("not_in_app", it.code) }
        val id = inApp()
        assertEquals(id, client.startChat("myproject").id)
        assertTrue(client.startChat("myproject", new = true).id != id)
        assertEquals(ClaudeMode.REMOTE_CONTROL, client.setMode("myproject", ClaudeMode.REMOTE_CONTROL).status.mode)
        assertEquals(listOf("myproject mode app", "myproject mode rc"), agent.actions)
    }

    @Test
    fun `a voice message reaches Claude word for word and the reply comes back with its spoken part`() {
        val chat = inApp()
        assertFalse(client.sendMessage(chat, "msg-0001", "Hi, hello, can you hear me?", voice = true))
        assertTrue(client.sendMessage(chat, "msg-0001", "Hi, hello, can you hear me?", voice = true))
        assertEquals(1, agent.chat.sent.size)
        assertEquals("Hi, hello, can you hear me?", agent.chat.sent[0].text)
        assertTrue(agent.chat.sent[0].voice)
        val page = client.events(chat, 0, 0)
        val reply = page.events.filterIsInstance<ChatEvent.Assistant>().single()
        assertEquals("<spoken>Yes, I can hear you.</spoken> You said: Hi, hello, can you hear me?", reply.text)
        assertTrue(page.events.last() is ChatEvent.TurnEnd)
    }

    @Test
    fun `speak mode end to end - heard words go out exactly and exactly the spoken part is said`() {
        val chat = inApp()
        val sync = ChatSync(client.chatApi(), chat, MemoryCache(), waitSeconds = 2)
        val speech = ScriptedSpeech()
        val voice = VoiceController(speech.input, speech.output, object : VoiceChat {
            override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
            override fun interrupt() = client.interrupt(chat)
            override fun answer(id: String, allow: Boolean) = client.answerPermission(chat, id, allow)
        })
        sync.onEvents = voice::onEvents
        sync.start(scope)
        try {
            voice.input(VoiceInput.MicTapped)  // hands-free
            speech.input.say("Hi, hello, can you hear me?")
            waitFor("the reply to be spoken") { speech.output.spoken.isNotEmpty() }
            assertEquals("Hi, hello, can you hear me?", agent.chat.sent.single().text)
            assertTrue(agent.chat.sent.single().voice)
            assertEquals(listOf("Yes, I can hear you."), speech.output.spoken)

            // The mic opens again after the voice is done (it listened along while Claude worked, and closed while it
            // talked), and a permission question is answered by voice.
            waitFor("the mic to reopen") {
                voice.state.value.phase == com.lilayam.dellservertools.core.voice.VoicePhase.LISTENING && speech.input.listening
            }
            speech.input.say("run the permission check")
            waitFor("the question") { speech.output.spoken.size == 2 }
            assertEquals("Claude wants to run a command. Allow it? Say yes or no.", speech.output.spoken[1])
            speech.input.say("yes")
            waitFor("the answer's reply") { speech.output.spoken.size == 3 }
            assertTrue(agent.chat.answers.single().endsWith(" allow"))
            assertEquals("Done, all 12 tests pass.", speech.output.spoken[2])
            assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
        } finally {
            voice.close()
            sync.stop()
            speech.close()
        }
    }

    @Test
    fun `hands-free the user can talk while Claude works, and the mic cuts Claude's voice off`() {
        val chat = inApp()
        val sync = ChatSync(client.chatApi(), chat, MemoryCache(), waitSeconds = 2)
        val speech = ScriptedSpeech(autoFinish = false)
        val voice = VoiceController(speech.input, speech.output, object : VoiceChat {
            override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
            override fun interrupt() = client.interrupt(chat)
            override fun answer(id: String, allow: Boolean) = client.answerPermission(chat, id, allow)
        })
        sync.onEvents = voice::onEvents
        sync.start(scope)
        try {
            voice.input(VoiceInput.MicTapped)
            // A slow turn: Claude is still working while the user goes on. A first reply arriving before the test saw
            // "One sec." would cut that line off and the rest would not apply, which a busy CI runner did once.
            speech.input.say("Hi, hello, can you hear me? Take it slow.")
            waitFor("the status line") { speech.output.statusSaying != null }
            speech.output.finishStatus()  // the background mic opens once "One sec." is said
            // Said while Claude works on the first: goes out as a second message, without waiting for the reply.
            speech.input.say("And a second question.")
            waitFor("both messages") { agent.chat.sent.size == 2 }
            agent.chat.finishSlow(chat, "<spoken>Yes, I can hear you.</spoken> Taking it slow.")
            waitFor("the reply to be spoken") { speech.output.speaking }
            // Talking over the reply: nobody listens, the voice goes on.
            speech.input.say("Wait, one more thing.")
            Thread.sleep(300)
            assertTrue(speech.output.speaking, "the user's voice cut Claude off")
            assertEquals(2, agent.chat.sent.size)
            // The mic does cut it off: the voice stops at once, the words go out as a normal message.
            voice.input(VoiceInput.MicTapped)
            waitFor("the voice to stop") { !speech.output.speaking }
            waitFor("the mic to open") { speech.input.listening }
            speech.input.say("Wait, one more thing.")
            waitFor("the third message") { agent.chat.sent.size == 3 }
            assertEquals(listOf("Hi, hello, can you hear me? Take it slow.", "And a second question.", "Wait, one more thing."),
                agent.chat.sent.map { it.text })
            assertEquals(0, agent.chat.interrupts)
            assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
        } finally {
            voice.close()
            sync.stop()
            speech.close()
        }
    }

    @Test
    fun `speak mode says the spoken part while the rest of the reply still streams, and only once`() {
        val chat = inApp()
        val sync = ChatSync(client.chatApi(), chat, MemoryCache(), waitSeconds = 2)
        val speech = ScriptedSpeech()
        val voice = VoiceController(speech.input, speech.output, object : VoiceChat {
            override fun sendVoice(text: String) = sync.enqueue(text, voice = true).id
            override fun interrupt() = client.interrupt(chat)
            override fun answer(id: String, allow: Boolean) = client.answerPermission(chat, id, allow)
        })
        sync.onEvents = voice::onEvents
        sync.onPartial = voice::onPartial
        sync.start(scope)
        try {
            voice.input(VoiceInput.MicPressed)
            speech.input.say("do something slow")
            voice.input(VoiceInput.MicReleased)
            waitFor("the message to reach Claude") { agent.chat.sent.isNotEmpty() }
            agent.chat.typing(chat, "<spoken>Working on it, about a minute.</spoken> First I")
            waitFor("the early spoken part") { speech.output.spoken.isNotEmpty() }
            assertEquals(listOf("Working on it, about a minute."), speech.output.spoken)
            assertTrue(sync.state.value.events.none { it is ChatEvent.TurnEnd }, "spoken only at the turn's end")
            agent.chat.typing(chat, "<spoken>Working on it, about a minute.</spoken> First I read the logs, then")
            agent.chat.finishSlow(chat, "<spoken>Working on it, about a minute.</spoken> First I read the logs, then fixed it.")
            waitFor("the turn's end") { sync.state.value.events.any { it is ChatEvent.TurnEnd } }
            waitFor("the turn to close") { voice.state.value.awaiting == 0 }
            assertEquals(listOf("Working on it, about a minute."), speech.output.spoken)
            assertTrue(speech.echoRisks.isEmpty(), speech.echoRisks.toString())
        } finally {
            voice.close()
            sync.stop()
            speech.close()
        }
    }

    @Test
    fun `switching from voice to typing in the same chat is per message`() {
        val chat = inApp()
        val sync = ChatSync(client.chatApi(), chat, MemoryCache(), waitSeconds = 1)
        sync.start(scope)
        sync.enqueue("first by voice", voice = true)
        waitFor("one reply") { sync.state.value.events.count { it is ChatEvent.TurnEnd } == 1 }
        sync.enqueue("then typed", voice = false)
        waitFor("two replies") { sync.state.value.events.count { it is ChatEvent.TurnEnd } == 2 }
        sync.stop()
        assertEquals(listOf(true, false), agent.chat.sent.map { it.voice })
        val replies = sync.state.value.events.filterIsInstance<ChatEvent.Assistant>().map { it.text }
        assertEquals(listOf("<spoken>Yes, I can hear you.</spoken> You said: first by voice", "You said: then typed"), replies)
    }

    @Test
    fun `stopping Claude ends a slow turn`() {
        val chat = inApp()
        client.sendMessage(chat, "msg-slow-1", "do something slow", voice = false)
        val p = client.events(chat, 0, 0)
        assertEquals("Working on it", p.partial?.text)
        // A long poll that already shows the partial waits for a change, here the interrupt.
        Thread { Thread.sleep(300); client.interrupt(chat) }.start()
        val next = client.events(chat, p.last, 2, p.partial)
        val end = next.events.filterIsInstance<ChatEvent.TurnEnd>().single()
        assertTrue(end.interrupted)
        assertEquals(1, agent.chat.interrupts)
    }

    @Test
    fun `permission deny and a second answer is refused`() {
        val chat = inApp()
        client.sendMessage(chat, "msg-perm-1", "needs permission", voice = false)
        val q = client.events(chat, 0, 0).events.filterIsInstance<ChatEvent.Permission>().single()
        assertEquals("Bash: npm test", q.summary)
        client.answerPermission(chat, q.id, false)
        val again = assertThrows<ClaudeApiException> { client.answerPermission(chat, q.id, true) }
        assertEquals("already_answered", again.code)
        val texts = client.events(chat, 0, 0).events.filterIsInstance<ChatEvent.Assistant>().map { it.text }
        assertEquals(listOf("OK, I won't run it."), texts)
    }

    @Test
    fun `a file uploads in chunks, resumes, and is sent with a message`() {
        val chat = inApp()
        val data = ByteArray(300_000) { (it * 7).toByte() }
        val id = "ab".repeat(16)
        // A first try that sent one chunk and lost the rest.
        client.uploadChunk(chat, id, "photo.png", 0, data.size.toLong(), data, 100_000)
        val file = ChatUploader(client::uploadChunk, chunkSize = 100_000, sleep = {})
            .upload(chat, "photo.png", data.size.toLong(), { off -> data.inputStream().apply { skip(off) } }, uploadId = id)
        assertEquals("image/png", file.mime)
        assertArrayEquals(data, agent.chat.uploaded(chat, id))
        client.sendMessage(chat, "msg-file-1", "what is in this", voice = false, files = listOf(id))
        val user = client.events(chat, 0, 0).events.filterIsInstance<ChatEvent.User>().single()
        assertEquals("photo.png", user.files.single().name)
        assertThrows<ClaudeApiException> { client.sendMessage(chat, "msg-file-2", "x", voice = false, files = listOf("cd".repeat(16))) }
            .also { assertEquals("unknown_file", it.code) }
    }

    @Test
    fun `a file Claude shares downloads whole and resumes from an offset`() {
        val chat = inApp()
        client.sendMessage(chat, "msg-share1", "share the report", voice = false)
        val f = client.events(chat, 0, 0).events.filterIsInstance<ChatEvent.FileShared>().single()
        assertEquals("report.txt", f.file.name)
        val whole = ByteArrayOutputStream()
        client.download(chat, f.file.fileId, whole)
        assertArrayEquals(agent.chat.sharedBytes, whole.toByteArray())
        val rest = ByteArrayOutputStream()
        client.download(chat, f.file.fileId, rest, from = 10)
        assertArrayEquals(agent.chat.sharedBytes.copyOfRange(10, agent.chat.sharedBytes.size), rest.toByteArray())
    }

    @Test
    fun `chats list, stop and delete`() {
        val chat = inApp()
        client.sendMessage(chat, "msg-list-1", "hello there", voice = false)
        assertEquals("hello there", client.chats("myproject").single().title)
        client.stopChat(chat)
        assertFalse(client.chats().single().running)
        client.deleteChat(chat)
        assertTrue(client.chats().isEmpty())
    }

    @Test
    fun `the permission mode changes per chat and Auto that isn't available says so`() {
        val chat = inApp()
        assertTrue(client.info().hasPermissionMode)
        assertEquals(PermissionMode.MANUAL, client.events(chat, 0, 0).chat?.permissionMode)
        client.setPermissionMode(chat, PermissionMode.ACCEPT_EDITS)
        val p = client.events(chat, 0, 0)
        assertEquals(ChatEvent.ModeChanged(p.last, p.events.last().time, "acceptEdits", null), p.events.last())
        assertEquals(PermissionMode.ACCEPT_EDITS, p.chat?.permissionMode)

        agent.chat.autoAvailable = false
        client.setPermissionMode(chat, PermissionMode.AUTO)
        val q = client.events(chat, p.last, 0)
        assertEquals("auto", (q.events.single() as ChatEvent.ModeChanged).requested)
        assertEquals(PermissionMode.MANUAL, q.chat?.permissionMode)
        assertEquals(listOf("acceptEdits", "auto"), agent.chat.modes)
    }

    @Test
    fun `sessions - each target sends exactly its fields, the list shows every conversation, archive hides one`() {
        agent.hasSessions = true
        assertTrue(client.info().hasSessions)
        val rc = agent.chat.addConversation("myproject", "Fix the login bug", updated = 1_600_000_000L)
        val first = client.startChat("myproject", ChatTarget.Last).id
        val second = client.startChat("myproject", ChatTarget.New).id
        assertEquals(first, client.startChat("myproject", ChatTarget.Chat(first)).id)
        val resumed = client.startChat("myproject", ChatTarget.Session(rc))
        assertEquals(rc, agent.chat.sessionOf(resumed.id))
        assertEquals(listOf(
            mapOf("folder" to "myproject"),
            mapOf("folder" to "myproject", "new" to true),
            mapOf("folder" to "myproject", "chat" to first),
            mapOf("folder" to "myproject", "session" to rc),
        ), agent.starts.map { JSONObject(it).toMap() })

        val listed = client.sessions("myproject")
        assertEquals(setOf(first, second, resumed.id), listed.mapNotNull { it.chat }.toSet())
        assertEquals("Fix the login bug", listed.single { it.session == rc }.title)
        client.archiveSession("myproject", rc, archived = true)
        assertEquals(setOf(rc), agent.chat.archivedIds())
        assertTrue(client.sessions("myproject").none { it.session == rc })
        assertEquals(listOf(rc), client.sessions("myproject", archived = true).map { it.session })
        client.archiveSession("myproject", rc, archived = false)
        assertTrue(agent.chat.archivedIds().isEmpty())
    }

    @Test
    fun `archive - Remote Control's conversation needs stopRemoteControl, a terminal's is reported`() {
        agent.hasSessions = true
        agent.startRemoteControl("myproject")
        val rc = agent.chat.addConversation("myproject", "rc work")
        val e = assertThrows<ClaudeApiException> { client.archiveSession("myproject", rc, archived = true) }
        assertEquals("remote_control_session", e.code)
        assertTrue(SessionArchive.needsRemoteControlStop(e))
        assertTrue(agent.chat.archivedIds().isEmpty())
        val done = client.archiveSession("myproject", rc, archived = true, stopRemoteControl = true)
        assertEquals(ArchiveResult(stoppedRemoteControl = true), done)
        assertEquals(setOf(rc), agent.chat.archivedIds())
        assertTrue("myproject stop" in agent.actions)
        assertEquals(true, JSONObject(agent.archives.last()).opt("stopRemoteControl"))

        val term = agent.chat.addConversation("myproject", "in a terminal")
        agent.openInTerminal += term
        assertEquals(ArchiveResult(openInTerminal = true), client.archiveSession("myproject", term, archived = true))
        assertTrue(!JSONObject(agent.archives.last()).has("stopRemoteControl"))  // sent only once the user agreed
    }

    @Test
    fun `Remote Control's conversation is refused until the app takes it over`() {
        agent.hasSessions = true
        agent.startRemoteControl("myproject")
        val rc = agent.chat.addConversation("myproject", "rc work")
        val e = assertThrows<ClaudeApiException> { client.startChat("myproject", ChatTarget.Session(rc)) }
        assertEquals("remote_control_session", e.code)
        val chat = client.startChat("myproject", ChatTarget.TakeOver(rc))
        assertEquals(rc, agent.chat.sessionOf(chat.id))
        assertEquals(mapOf("folder" to "myproject", "takeOver" to true, "session" to rc), JSONObject(agent.starts.last()).toMap())
        assertTrue("myproject stop" in agent.actions)
    }

    @Test
    fun `a session moves to Remote Control, the chats say so, and only take over brings it back`() {
        agent.hasSessions = true
        agent.hasMoveToRemoteControl = true
        assertTrue(client.info().hasMoveToRemoteControl)
        val rc = agent.chat.addConversation("myproject", "rc work")
        val chat = client.startChat("myproject", ChatTarget.Session(rc))
        assertEquals(rc, chat.session)
        val r = client.moveToRemoteControl("myproject", rc)
        assertEquals(mapOf("folder" to "myproject", "session" to rc), JSONObject(agent.moves.single()).toMap())
        assertEquals(ClaudeHealth.ONLINE, r.status.health)
        assertTrue(client.chats("myproject").single().movedToRemoteControl)
        assertTrue(client.sessions("myproject").single { it.session == rc }.remoteControl)
        val e = assertThrows<ClaudeApiException> { client.startChat("myproject", ChatTarget.Chat(chat.id)) }
        assertEquals("remote_control_session", e.code)
        assertEquals(chat.id, client.startChat("myproject", ChatTarget.TakeOver(rc)).id)
        assertFalse(client.chats("myproject").single().movedToRemoteControl)

        val empty = client.startChat("myproject", ChatTarget.New)
        val refused = assertThrows<ClaudeApiException> { client.moveToRemoteControl("myproject", empty.session!!) }
        assertEquals("empty_session", refused.code)
    }

    @Test
    fun `reactions - 👍 on the latest reply answers Claude, others stay silent, replace, remove and refusals`() {
        agent.hasReactions = true
        assertTrue(client.info().hasReactions)
        val id = inApp()
        client.sendMessage(id, "msg-react-1", "should I deploy", voice = false)
        waitFor("the reply") { client.events(id, 0, 0).events.any { it is ChatEvent.TurnEnd } }
        val reply = client.events(id, 0, 0).events.filterIsInstance<ChatEvent.Assistant>().single()

        assertFalse(client.react(id, reply.seq, "❤️"), "a heart never starts a turn")
        assertTrue(client.react(id, reply.seq, "👍"), "👍 on the latest reply answers it")
        waitFor("the answer turn") { client.events(id, 0, 0).events.count { it is ChatEvent.TurnEnd } == 2 }
        val evs = client.events(id, 0, 0).events
        val answer = evs.filterIsInstance<ChatEvent.User>().last()
        assertEquals(Triple("👍", reply.seq, false), Triple(answer.emoji, answer.target, answer.voice))
        assertEquals("[Reaction] 👍 on your message: \"You said: should I deploy\"", agent.chat.sent.last().text)
        assertEquals(listOf("❤️", "👍"), evs.filterIsInstance<ChatEvent.Reaction>().map { it.emoji })

        // Now an older reply: 👍 is silent; removing it is a null emoji.
        assertFalse(client.react(id, reply.seq, "👎"))
        client.react(id, reply.seq, null)
        assertEquals(listOf("${reply.seq} ❤️", "${reply.seq} 👍", "${reply.seq} 👎", "${reply.seq} none"), agent.chat.reactions)
        assertEquals(2, client.events(id, 0, 0).events.count { it is ChatEvent.TurnEnd })

        val user = evs.filterIsInstance<ChatEvent.User>().first()
        assertEquals("unknown_message", assertThrows<ClaudeApiException> { client.react(id, user.seq, "👍") }.code)
        assertEquals("bad_request", assertThrows<ClaudeApiException> { client.react(id, reply.seq, "🤡") }.code)
        assertTrue(agent.refused.isEmpty(), agent.refused.toString())
    }

    @Test
    fun `a reaction while the chat's runner is on older code says it will update, never unknown op`() {
        agent.hasReactions = true
        val id = inApp()
        client.sendMessage(id, "msg-react-2", "hello", voice = false)
        waitFor("the reply") { client.events(id, 0, 0).events.any { it is ChatEvent.TurnEnd } }
        val reply = client.events(id, 0, 0).events.filterIsInstance<ChatEvent.Assistant>().single()
        agent.chat.outdated = true
        val e = assertThrows<ClaudeApiException> { client.react(id, reply.seq, "❤️") }
        assertEquals(409, e.httpStatus)
        assertEquals("runner_outdated", e.code)
        assertEquals(ClaudeApiException.RUNNER_OUTDATED, e.userMessage())
        agent.chat.outdated = false  // restarted on the new code once Claude was done
        assertFalse(client.react(id, reply.seq, "❤️"))
    }

    @Test
    fun `a session is renamed with the exact request and the lists show the name`() {
        agent.hasSessions = true
        agent.hasRenameSession = true
        assertTrue(client.info().hasRenameSession)
        val conv = agent.chat.addConversation("myproject", "first prompt")
        assertEquals("Tailscale setup", client.renameSession("myproject", conv, "  Tailscale   setup "))
        assertEquals("Tailscale setup", client.sessions("myproject").single { it.session == conv }.title)
        val chat = client.startChat("myproject", ChatTarget.Session(conv))
        assertEquals("Tailscale setup", client.chats("myproject").single { it.id == chat.id }.title)
        val e = assertThrows<ClaudeApiException> { client.renameSession("myproject", conv, " ") }
        assertEquals("bad_title", e.code)
        val gone = assertThrows<ClaudeApiException> { client.renameSession("myproject", "00000000-0000-4000-8000-0000000000ff", "x") }
        assertEquals("unknown_session", gone.code)
    }
}
