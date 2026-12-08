package com.lilayam.dellservertools.core.claude

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatSyncTest {
    /** A PC that numbers what it accepts, may lose the answer to a send, or be unreachable. */
    private class FakeApi : ChatApi {
        val events = mutableListOf<ChatEvent>()
        val sends = mutableListOf<String>()
        var down = false
        var loseNextAnswer = false
        var refuse: ClaudeApiException? = null
        var pageSize = 500
        val asked = mutableListOf<Long>()
        val waits = mutableListOf<Int>()
        var stopAfterPolls = Int.MAX_VALUE
        var partial: ChatPartial? = null

        override fun events(chat: String, after: Long, waitSeconds: Int, seen: ChatPartial?): ChatEventsPage {
            waits += waitSeconds
            if (waits.size > stopAfterPolls) throw CancellationException("test over")
            if (down) throw IOException("no route")
            asked += after
            val fresh = events.filter { it.seq > after }
            val page = fresh.take(pageSize)
            return ChatEventsPage(page, events.lastOrNull()?.seq ?: 0, fresh.size > page.size, partial, null)
        }

        override fun send(chat: String, id: String, text: String, voice: Boolean, files: List<String>): Boolean {
            if (down) throw IOException("no route")
            refuse?.let { throw it }
            sends += id
            val dup = events.any { it is ChatEvent.User && it.id == id }
            if (!dup) events += ChatEvent.User(events.size + 1L, 0.0, id, text, voice, emptyList())
            if (loseNextAnswer) {
                loseNextAnswer = false
                throw IOException("connection reset")
            }
            return dup
        }
    }

    private class MemoryCache : ChatCache {
        val saved = mutableMapOf<String, CachedChat>()
        override fun load(key: String) = saved[key]
        override fun save(key: String, chat: CachedChat) {
            saved[key] = chat
        }
    }

    private val api = FakeApi()
    private val cache = MemoryCache()
    private fun sync() = ChatSync(api, "0123456789abcdef", cache, io = Dispatchers.Unconfined)

    @Test
    fun `a message shows at once, is delivered, then confirmed by its event`() = runBlocking {
        val s = sync()
        val m = s.enqueue("hello", voice = true)
        assertTrue(s.state.value.view.items.single().let { it is ChatItem.Message && it.pending })
        assertTrue(s.flushOnce())
        s.pollOnce(0)
        val item = s.state.value.view.items.single() as ChatItem.Message
        assertFalse(item.pending)
        assertEquals(listOf(m.id), api.sends)
        assertTrue(s.state.value.outgoing.isEmpty())
    }

    @Test
    fun `a lost answer is retried with the same id and the PC keeps one copy`() = runBlocking {
        val s = sync()
        s.enqueue("once", voice = false)
        api.loseNextAnswer = true
        assertFalse(s.flushOnce())
        assertTrue(s.flushOnce())
        s.pollOnce(0)
        assertEquals(1, api.events.size)
        assertEquals(2, api.sends.size)
        assertEquals(api.sends[0], api.sends[1])
    }

    @Test
    fun `a message already in the history is not sent again`() = runBlocking {
        val s = sync()
        val m = s.enqueue("x", voice = false)
        api.events += ChatEvent.User(1, 0.0, m.id, "x", false, emptyList())
        s.pollOnce(0)
        assertTrue(s.flushOnce())
        assertTrue(api.sends.isEmpty())
    }

    @Test
    fun `a refused message is marked failed, others keep going`() = runBlocking {
        val s = sync()
        val bad = s.enqueue("bad", voice = false)
        api.refuse = ClaudeApiException(400, "unknown_file", "unknown file")
        assertTrue(s.flushOnce())
        assertTrue(s.state.value.outgoing.single().failed)
        api.refuse = null
        s.retry(bad.id)
        assertTrue(s.flushOnce())
        assertEquals(listOf(bad.id), api.sends)
    }

    @Test
    fun `a message the PC refuses as too long keeps its text and says why, and a connection problem does not`() = runBlocking {
        val s = sync()
        val long = s.enqueue("x".repeat(5000), voice = false)
        api.refuse = ClaudeApiException(413, "too_large", "request too large")
        assertTrue(s.flushOnce())
        var m = s.state.value.outgoing.single()
        assertEquals(listOf(true, ChatSendFailure.TOO_LONG, "x".repeat(5000)), listOf(m.failed, m.failReason, m.text))
        assertFalse(ChatSendFailure.retryable(m.failReason))
        // The reason and the text survive an app restart.
        val again = sync().state.value.outgoing.single()
        assertEquals(ChatSendFailure.TOO_LONG, again.failReason)
        assertEquals(ChatTimeline.build(emptyList(), null, listOf(again)).items.filterIsInstance<ChatItem.Message>().single().failReason,
            ChatSendFailure.TOO_LONG)
        s.discard(long.id)

        s.enqueue("hello", voice = false)
        api.refuse = ClaudeApiException(400, "bad_request", "text: a string of at most 100000 characters")
        assertTrue(s.flushOnce())
        assertEquals(ChatSendFailure.TOO_LONG, s.state.value.outgoing.single().failReason)
        s.discard(s.state.value.outgoing.single().id)

        val other = s.enqueue("other", voice = false)
        api.refuse = ClaudeApiException(400, "unknown_file", "unknown file (upload it first)")
        assertTrue(s.flushOnce())
        m = s.state.value.outgoing.single()
        assertEquals("unknown file (upload it first)", m.failReason)
        assertTrue(ChatSendFailure.retryable(m.failReason))
        api.refuse = null
        s.retry(other.id)
        assertEquals(null, s.state.value.outgoing.single().failReason)

        // No connection: never marked failed, so the screen keeps showing "Sending" and retries by itself.
        api.down = true
        assertFalse(s.flushOnce())
        assertFalse(s.state.value.outgoing.single().failed)
    }

    @Test
    fun `an unreachable PC keeps the outbox and says offline`() = runBlocking {
        val s = sync()
        s.enqueue("wait for me", voice = false)
        api.down = true
        assertFalse(s.flushOnce())
        assertFalse(s.state.value.connected)
        assertEquals(1, s.state.value.outgoing.size)
    }

    @Test
    fun `history and the outbox survive an app restart, and polling resumes after the last event`() = runBlocking {
        api.events += ChatEvent.User(1, 0.0, "aaaaaaaa", "one", false, emptyList())
        api.events += ChatEvent.Assistant(2, 0.0, "reply")
        val first = sync()
        first.pollOnce(0)
        first.enqueue("not sent yet", voice = true)
        val again = sync()
        assertEquals(2, again.state.value.events.size)
        assertEquals("not sent yet", again.state.value.outgoing.single().text)
        api.events += ChatEvent.TurnEnd(3, 0.0, true, false, null)
        again.pollOnce(0)
        assertEquals(2L, api.asked.last())
        assertEquals(3, again.state.value.events.size)
    }

    @Test
    fun `a long history is caught up page by page, each event delivered once`() = runBlocking {
        repeat(1200) { api.events += ChatEvent.Assistant(it + 1L, 0.0, "e$it") }
        api.pageSize = 500
        val s = sync()
        val delivered = mutableListOf<Long>()
        s.onEvents = { evs -> delivered += evs.map { it.seq } }
        s.pollOnce(0)
        assertEquals((1L..1200L).toList(), delivered)
        s.pollOnce(0)
        assertEquals(1200, delivered.size)
    }

    @Test
    fun `reconnecting needs a failure, never just a first poll on its way`() {
        assertFalse(ChatSyncState().reconnecting, "a chat that is just opening is connecting, not reconnecting")
        assertFalse(ChatSyncState(events = listOf(ChatEvent.Assistant(1, 0.0, "cached reply"))).reconnecting,
            "a reopened chat showing its cached history isn't reconnecting")
        assertFalse(ChatSyncState(outgoing = listOf(OutgoingMessage("m1", "hi", false, emptyList()))).reconnecting)
        assertFalse(ChatSyncState(connected = true, error = null).reconnecting)
        assertTrue(ChatSyncState(error = "timeout").reconnecting)
        assertTrue(ChatSyncState(unreachable = true).reconnecting)
    }

    @Test
    fun `a failed send says reconnecting until the PC answers again`() = runBlocking {
        val s = sync()
        s.enqueue("hi", voice = false)
        api.down = true
        assertFalse(s.flushOnce())
        assertTrue(s.state.value.reconnecting)
        api.down = false
        s.pollOnce(0)
        assertFalse(s.state.value.reconnecting)
        assertTrue(s.state.value.connected)
    }

    @Test
    fun `the first poll and the one after a failure don't wait, so the PC is shown online at once`() = runBlocking {
        api.events += ChatEvent.Assistant(1, 0.0, "cached reply")
        sync().pollOnce(0)  // the phone's cache now has the history, as on a reopened chat
        api.waits.clear()
        api.stopAfterPolls = 3
        val s = ChatSync(api, "0123456789abcdef", cache, io = Dispatchers.Unconfined, retryDelaysMs = listOf(1))
        s.start(this)
        // Each poll returns at once in this fake: first without waiting, then long polls once online.
        delay(200)
        s.stop()
        assertEquals(listOf(0, 25, 25), api.waits.take(3))

        api.waits.clear()
        api.stopAfterPolls = 3
        api.down = true
        val again = ChatSync(api, "0123456789abcdef", cache, io = Dispatchers.Unconfined, retryDelaysMs = listOf(1))
        again.start(this)
        delay(200)
        again.stop()
        assertEquals(listOf(0, 0, 0), api.waits.take(3), "while the PC is unreachable every poll asks without waiting")
    }

    @Test
    fun `every poll hands on the reply being typed, after its new events`() = runBlocking {
        val s = sync()
        val seen = mutableListOf<String>()
        s.onEvents = { ev -> seen += "events ${ev.size}" }
        s.onPartial = { p -> seen += "partial ${p?.text}" }
        api.events += ChatEvent.User(1, 0.0, "m1", "hi", true, emptyList())
        api.partial = ChatPartial(1, "<spoken>Hi.</spoken>")
        s.pollOnce(0)
        api.partial = ChatPartial(1, "<spoken>Hi.</spoken> More")
        s.pollOnce(0)  // no new event, only the partial changed
        api.partial = null
        s.pollOnce(0)
        assertEquals(listOf("events 1", "partial <spoken>Hi.</spoken>", "partial <spoken>Hi.</spoken> More", "partial null"),
            seen)
    }
}
