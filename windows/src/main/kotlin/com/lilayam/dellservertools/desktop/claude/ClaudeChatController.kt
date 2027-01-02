package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatFile
import com.lilayam.dellservertools.core.claude.ChatItem
import com.lilayam.dellservertools.core.claude.ChatSync
import com.lilayam.dellservertools.core.claude.ChatSyncState
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ChatUploader
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSession
import com.lilayam.dellservertools.core.claude.chatApi
import com.lilayam.dellservertools.core.claude.target
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/** A file being attached to the next message. */
data class Attachment(val key: String, val name: String, val size: Long, val sent: Long = 0, val file: ChatFile? = null, val error: String? = null) {
    val done: Boolean get() = file != null
}

/** One step of "Bringing Claude up". */
data class ConnectStep(val label: String, val done: Boolean, val failed: Boolean = false)

data class ClaudeChatUiState(
    val folder: String = "",
    val host: String = "",
    val connecting: Boolean = false,
    val steps: List<ConnectStep> = emptyList(),
    val error: String? = null,
    val chat: ClaudeChatInfo? = null,
    val sync: ChatSyncState = ChatSyncState(),
    val attachments: List<Attachment> = emptyList(),
    /** Files being downloaded, by file id, with the bytes so far. */
    val downloads: Map<String, Long> = emptyMap(),
    /** Agent 1.4.0+: several sessions per folder, the sessions list shows. */
    val hasSessions: Boolean = false,
    /** "New session" was clicked in a chat with messages: asking before a new session starts. */
    val confirmNew: Boolean = false,
    val canMoveToRemoteControl: Boolean = false,
    val canReact: Boolean = false,
    val confirmMove: Boolean = false,
    val canRename: Boolean = false,
    val confirmRename: Boolean = false,
    /** This chat's conversation moved to Remote Control: the screen goes back to the PC. */
    val movedToRemoteControl: Boolean = false,
    /** Opening this conversation failed because Remote Control uses it: offering to move it into the app. */
    val takeOverOffer: String? = null,
    /** The PC's agent takes a permission mode per chat (1.3.0+): the mode picker shows. */
    val canPickMode: Boolean = false,
    /** A mode just picked, shown until the PC's `mode` event (after [pendingAfter]) confirms it. */
    val pendingMode: com.lilayam.dellservertools.core.claude.PermissionMode? = null,
    val pendingAfter: Long = 0,
    /** Speak mode is on: the speak panel shows instead of the typed chat. */
    val speaking: Boolean = false,
    val voice: com.lilayam.dellservertools.core.voice.VoiceState = com.lilayam.dellservertools.core.voice.VoiceState(),
    /** "What should Claude call you?" for speak mode's news lead-in; kept on this computer only. */
    val callName: String = "",
    val message: String? = null,
    /** Now, for the helpers' clocks: moved every [ChatHelpers.TICK_SECONDS] while one runs (Unix seconds). */
    val helperNow: Double = System.currentTimeMillis() / 1000.0,
) {
    /** The chat's permission mode as the screen shows it. */
    val mode: com.lilayam.dellservertools.core.claude.PermissionMode
        get() = pendingMode ?: chat?.permissionMode ?: com.lilayam.dellservertools.core.claude.PermissionMode.MANUAL
}

/** This computer's copy of each chat (history survives restarts and lost connections); no secrets in it. */
class FileChatCache(private val dir: File) : ChatCache {
    private fun file(key: String) = File(dir, key.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    override fun load(key: String): CachedChat? = runCatching { CachedChat.fromJson(file(key).readText()) }.getOrNull()

    override fun save(key: String, chat: CachedChat) {
        runCatching {
            dir.mkdirs()
            val f = file(key)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(chat.toJson())
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/**
 * In-app chat with Claude Code in one folder of a Linux PC (linux-agent/API.md, "In-app chats"), typed. A port of the
 * Android `ClaudeChatViewModel`, with speak mode (Windows speech, or whisper.cpp and Speech Dispatcher on Linux) and its
 * permission-mode picker (only the agent's four modes, never one that skips
 * permission checks; model and effort stay with the Claude app).
 */
class ClaudeChatController(
    private val scope: CoroutineScope,
    /** Where chat histories and downloaded files go (the app-data folder). */
    private val dataDir: File,
    /**
     * Speak mode's engines: Windows speech or, on Linux, [com.lilayam.dellservertools.desktop.voice.LinuxSpeech] in
     * the app, [com.lilayam.dellservertools.testing.ScriptedSpeech] in tests.
     */
    private val speech: () -> Pair<com.lilayam.dellservertools.core.voice.SpeechIn, com.lilayam.dellservertools.core.voice.SpeechOut> = {
        if (com.lilayam.dellservertools.desktop.linux.LinuxInstall.isLinux) {
            com.lilayam.dellservertools.desktop.voice.LinuxSpeech(com.lilayam.dellservertools.desktop.voice.WhisperModel(dataDir)).let { it to it }
        } else {
            com.lilayam.dellservertools.desktop.voice.WindowsSpeech().let { it to it }
        }
    },
) {
    private val _state = MutableStateFlow(ClaudeChatUiState())
    val state: StateFlow<ClaudeChatUiState> = _state.asStateFlow()

    @Volatile
    private var client: ClaudeHostClient? = null
    private var sync: ChatSync? = null
    private var syncJob: Job? = null
    private val cache = FileChatCache(File(dataDir, "claude-chats"))
    private val uploads = java.util.concurrent.ConcurrentHashMap<String, Job>()

    val sessions = ClaudeSessionList(scope) { client }

    /** The helper log open on screen, if any (agent feature `helpers`). */
    val helperLog = com.lilayam.dellservertools.core.claude.HelperLogFollower(scope) { helper, after ->
        val c = client ?: throw IllegalStateException("Not connected to the PC.")
        val chat = _state.value.chat?.id ?: throw IllegalStateException("No chat open.")
        c.helperLog(chat, helper, after)
    }

    /** Opens a helper's log (from the rail, or a chat's "Ran 1 agent" line). */
    fun openHelperLog(id: String) = helperLog.open(id, _state.value.sync.view.helpers.firstOrNull { it.id == id })

    fun closeHelperLog() = helperLog.close()

    /** A test's clock for the helpers; null: the computer's. */
    @Volatile
    var nowForTests: (() -> Double)? = null

    private fun now() = nowForTests?.invoke() ?: (System.currentTimeMillis() / 1000.0)

    init {
        // A running helper's clock moves on its own, in steps, on the controller's real-thread scope.
        scope.launch {
            while (isActive) {
                _state.update { it.copy(helperNow = now()) }
                delay(com.lilayam.dellservertools.core.claude.ChatHelpers.TICK_SECONDS * 1000)
            }
        }
    }

    private var voice: com.lilayam.dellservertools.core.voice.VoiceController? = null
    private var speechOut: com.lilayam.dellservertools.core.voice.SpeechOut? = null
    private var voiceJob: Job? = null
    /** Mic clicks made while the chat is still connecting: replayed once speak mode is up, never dropped. */
    private val earlyVoiceInputs = mutableListOf<com.lilayam.dellservertools.core.voice.VoiceInput>()
    private val speakSettings = SpeakSettings(File(dataDir, "speak.json"))

    /**
     * Opens [target] in [folder] (by default the chat used last), in speak mode with [speak] (by default as it was:
     * a new session or another one from the list keeps talking).
     */
    fun open(client: ClaudeHostClient, folder: String, target: ChatTarget = ChatTarget.Last, speak: Boolean = _state.value.speaking) {
        close()
        this.client = client
        _state.value = ClaudeChatUiState(folder = folder, host = client.baseUrl.substringAfter("://").substringBeforeLast(":"),
            connecting = true, steps = listOf(ConnectStep("Agent reached over Tailscale", false)),
            speaking = speak, callName = speakSettings.callName)
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val info = client.info()
                _state.update {
                    it.copy(canPickMode = info.hasPermissionMode && !ClaudeAssistant.isOneOff(folder),
                        hasSessions = info.hasSessions && !ClaudeAssistant.isOneOff(folder),
                        canMoveToRemoteControl = info.hasMoveToRemoteControl && !ClaudeAssistant.isReserved(folder),
                        canRename = info.hasRenameSession, canReact = info.hasReactions)
                }
                step(0, "Agent reached over Tailscale")
                addStep("Starting Claude in ${ClaudeAssistant.place(folder)}")
                client.startChat(folder, target)
            }
            if (client !== this@ClaudeChatController.client) return@launch
            result.onSuccess { chat ->
                step(1, "Claude is up in ${ClaudeAssistant.place(folder)}")
                attach(client, chat)
            }.onFailure { e ->
                val rcHasIt = e is ClaudeApiException && e.code == "remote_control_session" && target is ChatTarget.Session
                _state.update { s ->
                    s.copy(connecting = false, error = ClaudeErrors.describe(e, "claude-chat"),
                        takeOverOffer = if (rcHasIt) (target as ChatTarget.Session).session else null,
                        steps = s.steps.mapIndexed { i, st -> if (i == s.steps.lastIndex && !st.done) st.copy(failed = true) else st })
                }
            }
        }
    }

    private fun step(i: Int, label: String) = _state.update { s ->
        s.copy(steps = s.steps.mapIndexed { j, st -> if (j == i) ConnectStep(label, true) else st })
    }

    private fun addStep(label: String) = _state.update { it.copy(steps = it.steps + ConnectStep(label, false)) }

    private fun attach(client: ClaudeHostClient, chat: ClaudeChatInfo) {
        val key = "${client.baseUrl.substringAfter("://")}-${chat.id}"
        val s = ChatSync(client.chatApi(), chat.id, cache, key)
        sync = s
        s.onEvents = { events -> voice?.onEvents(events) }
        s.onPartial = { p -> voice?.onPartial(p) }
        _state.update { it.copy(connecting = false, error = null, chat = chat, sync = s.state.value) }
        syncJob = scope.launch {
            s.state.collect { st ->
                _state.update {
                    val confirmed = it.pendingMode != null &&
                        st.events.any { e -> e is com.lilayam.dellservertools.core.claude.ChatEvent.ModeChanged && e.seq > it.pendingAfter }
                    it.copy(sync = st, chat = st.chat ?: it.chat, pendingMode = if (confirmed) null else it.pendingMode)
                }
            }
        }
        s.start(scope)
        if (_state.value.speaking) startVoice()
    }

    /** Asks first when this chat has messages (it stays saved, reachable from the sessions list). */
    fun newChat() {
        val hasMessages = _state.value.sync.events.any { it is ChatEvent.User } || _state.value.sync.outgoing.isNotEmpty()
        if (hasMessages && !ClaudeAssistant.isOneOff(_state.value.folder)) _state.update { it.copy(confirmNew = true) } else startNewChat()
    }

    fun cancelNewChat() = _state.update { it.copy(confirmNew = false) }

    fun startNewChat() {
        val c = client ?: return
        sessions.hide()
        open(c, _state.value.folder, ChatTarget.New)
    }

    fun showSessions() = sessions.show(_state.value.folder)

    /** Switches to another session; the one left keeps going on the PC. */
    fun openSession(s: ClaudeSession) {
        val c = client ?: return
        sessions.hide()
        open(c, _state.value.folder, s.target())
    }

    fun askMoveToRemoteControl() = _state.update { it.copy(confirmMove = true) }

    fun cancelMoveToRemoteControl() = _state.update { it.copy(confirmMove = false) }

    /** Moves this chat's conversation to Remote Control (the chat stops; Sessions moves it back). */
    fun moveToRemoteControl() {
        val chat = _state.value.chat ?: return
        val session = chat.session ?: return
        _state.update { it.copy(confirmMove = false) }
        moveToRemoteControl(ClaudeSession(session, chat.title, chat.updated, false, chat.id, chat.running, chat.busy))
    }

    fun moveToRemoteControl(s: ClaudeSession) {
        sessions.moveToRemoteControl(_state.value.folder, s, onFailed = { msg -> _state.update { it.copy(message = msg) } }) {
            if (s.chat != null && s.chat == _state.value.chat?.id) {
                sessions.hide()
                _state.update { it.copy(movedToRemoteControl = true) }
            }
        }
    }

    fun askRename() = _state.update { it.copy(confirmRename = true) }

    fun cancelRename() = _state.update { it.copy(confirmRename = false) }

    fun rename(title: String) {
        val chat = _state.value.chat ?: return
        val session = chat.session ?: return
        _state.update { it.copy(confirmRename = false) }
        rename(ClaudeSession(session, chat.title, chat.updated, false, chat.id, chat.running, chat.busy), title)
    }

    fun rename(s: ClaudeSession, title: String) {
        sessions.rename(_state.value.folder, s, title, onFailed = { msg -> _state.update { it.copy(message = msg) } }) { t ->
            _state.update { st ->
                if (st.chat?.session == s.session) st.copy(chat = st.chat.copy(title = t), message = "Renamed to “$t”.") else st
            }
        }
    }

    /** Moves Remote Control's conversation into the app (Remote Control stops). */
    fun takeOver() {
        val c = client ?: return
        open(c, _state.value.folder, ChatTarget.TakeOver(_state.value.takeOverOffer))
    }

    fun retryConnect() {
        val c = client ?: return
        open(c, _state.value.folder)
    }

    // ------------------------------------------------------------------ typing

    fun send(text: String) {
        val s = sync ?: return
        val atts = _state.value.attachments
        if (atts.any { !it.done && it.error == null }) {
            _state.update { it.copy(message = "Wait for the files to finish uploading.") }
            return
        }
        val files = atts.mapNotNull { it.file }
        if (text.isBlank() && files.isEmpty()) return
        s.enqueue(text.trim(), voice = false, files = files)
        _state.update { it.copy(attachments = emptyList()) }
    }

    fun retry(id: String) = sync?.retry(id)

    fun discard(id: String) = sync?.discard(id)

    fun interrupt() {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { c.interrupt(chat) }
                .onFailure { e -> _state.update { it.copy(message = "Couldn't stop Claude: ${ClaudeErrors.describe(e, "claude-chat")}") } }
        }
    }

    /** Answers Claude's question to use a tool (allow once / deny). */
    /** Switches the chat's permission mode (the Claude app's mode sheet); Claude follows at once, even mid-turn. */
    fun setPermissionMode(mode: com.lilayam.dellservertools.core.claude.PermissionMode) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        if (mode == _state.value.mode) return  // the PC logs no event for an unchanged mode
        _state.update { it.copy(pendingMode = mode, pendingAfter = it.sync.lastSeq) }
        scope.launch(Dispatchers.IO) {
            runCatching { c.setPermissionMode(chat, mode) }.onFailure { e ->
                _state.update { it.copy(pendingMode = null, message = "Couldn't change the mode: ${ClaudeErrors.describe(e, "claude-chat")}") }
            }
        }
    }

    fun answer(id: String, allow: Boolean) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { c.answerPermission(chat, id, allow) }.onFailure { e ->
                val msg = if (e is ClaudeApiException && e.code == "already_answered") "That question was already answered."
                else "Couldn't answer: ${ClaudeErrors.describe(e, "claude-chat")}"
                _state.update { it.copy(message = msg) }
            }
        }
    }

    /** Reacts to Claude's [reply] with [emoji]; the reply's own emoji again removes it. */
    fun react(reply: ChatItem.Reply, emoji: String) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        val seq = reply.seq ?: return
        if (!_state.value.canReact) return
        val next = if (reply.reaction == emoji) null else emoji
        scope.launch(Dispatchers.IO) {
            runCatching { c.react(chat, seq, next) }
                .onFailure { e -> _state.update { it.copy(message = "Couldn't react: ${ClaudeErrors.describe(e, "claude-chat")}") } }
        }
    }

    // ------------------------------------------------------------------ attachments

    /** Uploads [file] in chunks (resuming after a dropped connection) to attach it to the next message. */
    fun attach(file: File) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        val name = file.name
        val size = file.length()
        val key = ChatSync.newId()
        _state.update { it.copy(attachments = it.attachments + Attachment(key, name, size)) }
        uploads[key] = scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val uploader = ChatUploader({ ch, id, n, off, tot, b, len -> c.uploadChunk(ch, id, n, off, tot, b, len) })
                uploader.upload(chat, name, size, { offset ->
                    FileInputStream(file).also { input ->
                        var skipped = 0L
                        while (skipped < offset) {
                            val n = input.skip(offset - skipped)
                            if (n <= 0) break
                            skipped += n
                        }
                    }
                }, uploadId = key, progress = { sent ->
                    _state.update { s -> s.copy(attachments = s.attachments.map { if (it.key == key) it.copy(sent = sent) else it }) }
                })
            }
            result.onSuccess { f ->
                _state.update { s -> s.copy(attachments = s.attachments.map { if (it.key == key) it.copy(file = f, sent = f.size, size = f.size) else it }) }
            }.onFailure { e ->
                _state.update { s -> s.copy(attachments = s.attachments.map { if (it.key == key) it.copy(error = ClaudeErrors.describe(e, "claude-chat")) else it }) }
            }
            uploads.remove(key)
        }
    }

    fun removeAttachment(key: String) {
        uploads.remove(key)?.cancel()
        _state.update { s -> s.copy(attachments = s.attachments.filterNot { it.key == key }) }
    }

    /** Downloads a chat file into `claude-files/` (resuming a partial one), then hands it to [then]. */
    fun download(file: ChatFile, then: (File) -> Unit) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        if (file.fileId in _state.value.downloads) return
        val dest = ChatFiles.destination(File(dataDir, "claude-files"), file)
        if (dest.length() == file.size && file.size > 0) {
            then(dest)
            return
        }
        _state.update { it.copy(downloads = it.downloads + (file.fileId to 0L)) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                dest.parentFile.mkdirs()
                val part = File(dest.parentFile, dest.name + ".part")
                var tries = 0
                while (part.length() < file.size || file.size == 0L) {
                    try {
                        java.io.FileOutputStream(part, true).use { out -> c.download(chat, file.fileId, out, part.length()) }
                        if (file.size == 0L) break
                    } catch (e: IOException) {
                        if (e is ClaudeApiException && e.httpStatus in 400..499 && e.httpStatus != 416) throw e
                        if (++tries > 5) throw e
                        delay(1_000L * tries)
                    }
                    _state.update { it.copy(downloads = it.downloads + (file.fileId to part.length())) }
                }
                Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                dest
            }
            _state.update { it.copy(downloads = it.downloads - file.fileId) }
            result.onSuccess(then).onFailure { e ->
                _state.update { it.copy(message = "Couldn't download ${file.name}: ${ClaudeErrors.describe(e, "claude-chat")}") }
            }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    // ------------------------------------------------------------------ speak mode

    /** Speak mode on: Windows listens and talks; replies are said from their `<spoken>` part, the full one stays in chat. */
    fun startSpeaking() {
        _state.update { it.copy(speaking = true) }
        startVoice()  // still connecting: attach() starts it once the chat is up
    }

    private fun startVoice() {
        if (voice != null || sync == null) return
        val (input, output) = speech()
        speechOut = output
        val v = com.lilayam.dellservertools.core.voice.VoiceController(input, output, object : com.lilayam.dellservertools.core.voice.VoiceChat {
            override fun sendVoice(text: String): String = sync!!.enqueue(text, voice = true).id
            override fun interrupt() = this@ClaudeChatController.interrupt()
            override fun answer(id: String, allow: Boolean) = this@ClaudeChatController.answer(id, allow)
        }, later = { ms, block -> scope.launch { delay(ms); block() } },
            timer = { ms, block -> scope.launch { delay(ms); block() } },
            endpointTimer = { ms, block -> scope.launch { delay(ms); block() } },
            // The mic and the speakers are the computer's own: no phone-call route to wait out, a short settle is enough.
            settleMs = com.lilayam.dellservertools.core.voice.VoiceController.REPLY_SETTLE_MS,
            clock = { System.nanoTime() / 1_000_000 },
            callName = { _state.value.callName })
        v.seed(_state.value.sync.events)
        voice = v
        voiceJob = scope.launch { v.state.collect { vs -> _state.update { it.copy(voice = vs) } } }
        // An open question waiting already is asked out loud.
        _state.value.sync.view.openPermission?.let { p ->
            v.input(com.lilayam.dellservertools.core.voice.VoiceInput.PermissionAsked(
                com.lilayam.dellservertools.core.voice.VoiceQuestion(p.id, p.tool, p.summary)))
        }
        synchronized(earlyVoiceInputs) { earlyVoiceInputs.toList().also { earlyVoiceInputs.clear() } }.forEach(v::input)
        _state.update { it.copy(speaking = true) }
    }

    /** Back to typing: the mic closes and the voice stops; the chat keeps running on the PC. */
    fun stopSpeaking() {
        synchronized(earlyVoiceInputs) { earlyVoiceInputs.clear() }
        voice?.close()
        voice = null
        (speechOut as? AutoCloseable)?.let { c -> Thread { runCatching { c.close() } }.apply { isDaemon = true }.start() }
        speechOut = null
        voiceJob?.cancel()
        voiceJob = null
        _state.update { it.copy(speaking = false, voice = com.lilayam.dellservertools.core.voice.VoiceState()) }
    }

    fun voiceInput(i: com.lilayam.dellservertools.core.voice.VoiceInput) {
        val v = voice
        when {
            v != null -> v.input(i)
            _state.value.speaking && (i == com.lilayam.dellservertools.core.voice.VoiceInput.MicTapped ||
                i == com.lilayam.dellservertools.core.voice.VoiceInput.MicPressed ||
                i == com.lilayam.dellservertools.core.voice.VoiceInput.MicReleased) ->
                synchronized(earlyVoiceInputs) { earlyVoiceInputs += i }
        }
    }

    /** Saves the name as typed (capped; trimmed when spoken, so a space inside it can still be typed). */
    fun setCallName(raw: String) {
        val capped = raw.take(com.lilayam.dellservertools.core.voice.VoiceName.MAX_LENGTH)
        _state.update { it.copy(callName = capped) }
        speakSettings.callName = capped
    }

    fun close() {
        stopSpeaking()
        helperLog.close()
        sync?.stop()
        sync = null
        syncJob?.cancel()
        syncJob = null
        uploads.values.forEach { it.cancel() }
        uploads.clear()
    }
}

/** Where a downloaded chat file goes, and whether it is safe to hand straight to its default app. */
object ChatFiles {
    /**
     * `base/<fileId>/<name>`, both cleaned so a name from the PC (`..\..\x.exe`, `C:`, control characters) can never
     * leave [base] or make an odd Windows file name.
     */
    fun destination(base: File, file: ChatFile): File {
        val id = file.fileId.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.').ifBlank { "file" }
        val name = file.name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\x00-\\x1f<>:\"|?*]"), "_").trim(' ', '.').ifBlank { "file" }.take(150)
        val dest = File(File(base, id), name)
        require(dest.canonicalPath.startsWith(base.canonicalPath + File.separator)) { "bad file name" }
        return dest
    }

    /** Types opened directly; anything else (scripts, executables, HTML) only has its folder shown. */
    private val OPENABLE = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "pdf", "txt", "md", "log", "csv", "json",
        "mp3", "wav", "ogg", "m4a", "flac", "mp4", "webm", "mov", "mkv",
    )

    fun safeToOpen(file: File): Boolean = file.extension.lowercase() in OPENABLE
}

/**
 * Speak mode's own settings in the data folder, never sent to the PC and never logged: [callName] is what Claude's
 * news lead-in calls the user ("Hey Sam, by the way, ..."), empty by default.
 */
class SpeakSettings(private val file: File) {
    var callName: String
        get() = com.lilayam.dellservertools.core.voice.VoiceName.clean(
            runCatching { org.json.JSONObject(file.readText()).optString("call_name") }.getOrDefault(""))
        set(value) {
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(org.json.JSONObject().put("call_name", com.lilayam.dellservertools.core.voice.VoiceName.clean(value)).toString())
            }
        }
}
