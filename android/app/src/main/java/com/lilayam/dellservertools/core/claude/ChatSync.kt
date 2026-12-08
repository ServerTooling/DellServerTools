package com.lilayam.dellservertools.core.claude

import java.io.IOException
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The calls [ChatSync] needs; [ClaudeHostClient] in the app, a fake in tests. */
interface ChatApi {
    fun events(chat: String, after: Long, waitSeconds: Int, seen: ChatPartial?): ChatEventsPage
    fun send(chat: String, id: String, text: String, voice: Boolean, files: List<String>): Boolean
}

fun ClaudeHostClient.chatApi(): ChatApi = object : ChatApi {
    override fun events(chat: String, after: Long, waitSeconds: Int, seen: ChatPartial?) =
        this@chatApi.events(chat, after, waitSeconds, seen)

    override fun send(chat: String, id: String, text: String, voice: Boolean, files: List<String>) =
        this@chatApi.sendMessage(chat, id, text, voice, files)
}

/** Why a message the PC refused can't be sent as it is, in words for the chat screen. */
object ChatSendFailure {
    /** The agent's body limit (413, or an older agent's 4096 bytes) or its text limit (400): retrying changes nothing. */
    const val TOO_LONG = "Too long for this PC's agent. Attach it as a file instead."

    fun reason(e: ClaudeApiException): String = when {
        e.httpStatus == 413 || (e.httpStatus == 400 && e.message.orEmpty().startsWith("text:")) -> TOO_LONG
        else -> e.userMessage()
    }

    /** Retry only helps when the PC might answer differently next time. */
    fun retryable(reason: String?): Boolean = reason != TOO_LONG
}

/** A chat as the phone keeps it between app starts: the history it has seen and messages not yet confirmed. */
data class CachedChat(val events: List<ChatEvent>, val outgoing: List<OutgoingMessage>) {
    fun toJson(): String = JSONObject()
        .put("events", JSONArray(events.map(ClaudeChatJson::toJson)))
        .put("outgoing", JSONArray(outgoing.map { m ->
            JSONObject().put("id", m.id).put("text", m.text).put("voice", m.voice).put("failed", m.failed).put("failReason", m.failReason ?: JSONObject.NULL)
                .put("files", JSONArray(m.files.map(ClaudeChatJson::fileJson)))
        }))
        .toString()

    companion object {
        fun fromJson(text: String?): CachedChat? = runCatching {
            val o = JSONObject(text ?: return null)
            val ev = o.optJSONArray("events") ?: JSONArray()
            val out = o.optJSONArray("outgoing") ?: JSONArray()
            CachedChat(
                (0 until ev.length()).map { ClaudeChatJson.event(ev.getJSONObject(it)) },
                (0 until out.length()).map { i ->
                    val m = out.getJSONObject(i)
                    val files = m.optJSONArray("files") ?: JSONArray()
                    OutgoingMessage(m.getString("id"), m.optString("text"), m.optBoolean("voice"),
                        (0 until files.length()).map { ClaudeChatJson.file(files.getJSONObject(it)) }, m.optBoolean("failed"),
                        m.optString("failReason").ifEmpty { null })
                },
            )
        }.getOrNull()
    }
}

/** Where [ChatSync] keeps [CachedChat]s (app-private files in the app; memory in tests). */
interface ChatCache {
    fun load(key: String): CachedChat?
    fun save(key: String, chat: CachedChat)
}

data class ChatSyncState(
    val events: List<ChatEvent> = emptyList(),
    val partial: ChatPartial? = null,
    val outgoing: List<OutgoingMessage> = emptyList(),
    val chat: ClaudeChatInfo? = null,
    /** The last poll reached the PC. */
    val connected: Boolean = false,
    val error: String? = null,
    /** A poll or a send couldn't reach the PC since it last answered. */
    val unreachable: Boolean = false,
) {
    val lastSeq: Long get() = events.lastOrNull()?.seq ?: 0

    /**
     * The PC couldn't be reached since it last answered. Never just because the first poll is on its way, even with a
     * history from the phone's cache on screen: a reopened chat isn't reconnecting.
     */
    val reconnecting: Boolean get() = !connected && (unreachable || error != null)
    val view: ChatView get() = ChatTimeline.build(events, partial, outgoing)
}

/**
 * Keeps one chat in step with the PC: long-polls its events (resuming after the last one it has, so a lost
 * connection, a killed app or a restarted agent loses nothing and shows nothing twice) and delivers messages from an
 * outbox. Each message keeps the id it was given when typed, so a retry after a lost answer is a no-op on the PC.
 */
class ChatSync(
    private val api: ChatApi,
    val chatId: String,
    private val cache: ChatCache,
    private val cacheKey: String = chatId,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val waitSeconds: Int = 25,
    private val retryDelaysMs: List<Long> = listOf(1_000, 2_000, 4_000, 8_000, 15_000),
) {
    private val _state = MutableStateFlow(ChatSyncState())
    val state: StateFlow<ChatSyncState> = _state.asStateFlow()

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var jobs: List<Job> = emptyList()

    /** Called on the PC's events as they arrive (after the state has them): speak mode listens here. */
    var onEvents: (List<ChatEvent>) -> Unit = {}

    /** Called after every poll with the reply being typed (after [onEvents]): speak mode says a reply early here. */
    var onPartial: (ChatPartial?) -> Unit = {}

    init {
        cache.load(cacheKey)?.let { c -> _state.value = ChatSyncState(events = c.events.sortedBy { it.seq }, outgoing = c.outgoing) }
    }

    fun start(scope: CoroutineScope) {
        if (jobs.any { it.isActive }) return
        jobs = listOf(scope.launch { pollLoop() }, scope.launch { sendLoop() })
        wake.trySend(Unit)
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
    }

    /** Queues a message and returns it; it is shown at once and delivered as soon as the PC can be reached. */
    fun enqueue(text: String, voice: Boolean, files: List<ChatFile> = emptyList()): OutgoingMessage {
        val m = OutgoingMessage(newId(), text, voice, files)
        _state.update { it.copy(outgoing = it.outgoing + m) }
        persist()
        wake.trySend(Unit)
        return m
    }

    /** Tries a failed message again (same id). */
    fun retry(id: String) {
        _state.update { s -> s.copy(outgoing = s.outgoing.map { if (it.id == id) it.copy(failed = false, failReason = null) else it }) }
        persist()
        wake.trySend(Unit)
    }

    fun discard(id: String) {
        _state.update { s -> s.copy(outgoing = s.outgoing.filterNot { it.id == id }) }
        persist()
    }

    /** One poll: what [pollLoop] does each time round; public for tests. */
    suspend fun pollOnce(wait: Int = waitSeconds) {
        val s = _state.value
        var page = withContext(io) { api.events(chatId, s.lastSeq, wait, s.partial) }
        merge(page)
        while (page.more) {  // catching up on a long history: the rest at once, without waiting
            page = withContext(io) { api.events(chatId, _state.value.lastSeq, 0, _state.value.partial) }
            merge(page)
        }
    }

    /** Sends every queued message once, in order; public for tests. Returns false if the PC couldn't be reached. */
    suspend fun flushOnce(): Boolean {
        for (m in _state.value.outgoing.filter { !it.failed }) {
            if (_state.value.events.any { it is ChatEvent.User && it.id == m.id }) continue
            try {
                withContext(io) { api.send(chatId, m.id, m.text, m.voice, m.files.map { it.fileId }) }
            } catch (e: ClaudeApiException) {
                if (e.httpStatus in 400..499 && e.httpStatus != 409 && e.httpStatus != 429) {
                    _state.update { st -> st.copy(outgoing = st.outgoing.map { if (it.id == m.id) it.copy(failed = true, failReason = ChatSendFailure.reason(e)) else it },
                        error = e.message) }
                    persist()
                    continue
                }
                _state.update { it.copy(error = e.message) }
                return false
            } catch (e: IOException) {
                _state.update { it.copy(connected = false, unreachable = true) }
                return false
            }
        }
        return true
    }

    private suspend fun pollLoop() {
        var failures = 0
        while (currentCoroutineContextActive()) {
            try {
                // Until the PC has answered (first poll, or after a failure) ask without waiting: a long poll with
                // nothing new would keep "Reconnecting" on screen for its whole wait while the PC is fine.
                pollOnce(if (_state.value.connected) waitSeconds else 0)
                failures = 0
            } catch (e: IOException) {
                _state.update { it.copy(connected = false, unreachable = true, error = e.message) }
                if (e is ClaudeApiException && e.httpStatus in 400..499 && e.code != "busy") {
                    _state.update { it.copy(error = e.message) }
                }
                delay(retryDelaysMs[minOf(failures, retryDelaysMs.lastIndex)])
                failures++
            }
        }
    }

    private suspend fun sendLoop() {
        var failures = 0
        while (currentCoroutineContextActive()) {
            wake.receive()
            while (!flushOnce()) {
                delay(retryDelaysMs[minOf(failures, retryDelaysMs.lastIndex)])
                failures++
            }
            failures = 0
        }
    }

    private suspend fun currentCoroutineContextActive(): Boolean = kotlin.coroutines.coroutineContext.isActive

    private fun merge(page: ChatEventsPage) {
        var fresh: List<ChatEvent> = emptyList()
        _state.update { s ->
            val last = s.lastSeq
            fresh = page.events.filter { it.seq > last }.sortedBy { it.seq }
            val events = s.events + fresh
            val confirmed = events.filterIsInstance<ChatEvent.User>().map { it.id }.toHashSet()
            s.copy(events = events, partial = page.partial, chat = page.chat ?: s.chat, connected = true, error = null,
                unreachable = false, outgoing = s.outgoing.filterNot { it.id in confirmed })
        }
        if (fresh.isNotEmpty()) {
            persist()
            onEvents(fresh)
        }
        onPartial(page.partial)
    }

    private fun persist() {
        val s = _state.value
        cache.save(cacheKey, CachedChat(s.events.takeLast(MAX_CACHED_EVENTS), s.outgoing))
    }

    companion object {
        const val MAX_CACHED_EVENTS = 2_000
        private val random = SecureRandom()

        fun newId(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** The upload call [ChatUploader] needs ([ClaudeHostClient.uploadChunk] in the app). */
fun interface ChunkApi {
    fun chunk(chat: String, uploadId: String, name: String, offset: Long, total: Long, bytes: ByteArray, length: Int): UploadProgress
}

/**
 * Uploads one file in signed chunks. The upload id is fixed for the file, so a chunk whose answer was lost is never
 * stored twice: the PC answers `wrong_offset` with what it has, and the upload carries on from there.
 */
class ChatUploader(
    private val api: ChunkApi,
    private val chunkSize: Int = 1 shl 20,
    private val retries: Int = 6,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    /** [open] gives the file's bytes from an offset on. Blocking; call it off the main thread. */
    fun upload(chat: String, name: String, total: Long, open: (Long) -> java.io.InputStream,
               uploadId: String = ChatSync.newId(), progress: (Long) -> Unit = {}): ChatFile {
        require(total > 0) { "empty file" }
        var offset = 0L
        var failures = 0
        val buf = ByteArray(chunkSize)
        while (true) {
            try {
                open(offset).use { input ->
                    while (true) {
                        val n = readFully(input, buf, (total - offset).coerceAtMost(chunkSize.toLong()).toInt())
                        if (n <= 0) throw IOException("the file ended early")
                        val r = api.chunk(chat, uploadId, name, offset, total, buf, n)
                        offset = r.received
                        progress(offset)
                        failures = 0
                        if (r.done) return r.file ?: throw IOException("the PC didn't return the file")
                    }
                }
            } catch (e: ClaudeApiException) {
                if (e.code == "wrong_offset" && e.received >= 0) {
                    offset = e.received
                    continue
                }
                if (e.httpStatus in 400..499 && e.httpStatus != 429) throw e
                if (++failures > retries) throw e
                sleep(1_000L shl minOf(failures, 4))
            } catch (e: IOException) {
                if (++failures > retries) throw e
                sleep(1_000L shl minOf(failures, 4))
            }
        }
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray, want: Int): Int {
        var n = 0
        while (n < want) {
            val r = input.read(buf, n, want - n)
            if (r < 0) break
            n += r
        }
        return n
    }
}
