package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.logs.AppLog
import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lilayam.dellservertools.core.claude.HelperLogFollower
import com.lilayam.dellservertools.core.claude.CachedChat
import com.lilayam.dellservertools.core.claude.ChatEvent
import com.lilayam.dellservertools.core.claude.ChatCache
import com.lilayam.dellservertools.core.claude.ChatFile
import com.lilayam.dellservertools.core.claude.ChatItem
import com.lilayam.dellservertools.core.claude.ChatSync
import com.lilayam.dellservertools.core.claude.ChatSyncState
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ChatUploader
import com.lilayam.dellservertools.core.claude.ClaudeSession
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.PermissionMode
import com.lilayam.dellservertools.core.claude.chatApi
import com.lilayam.dellservertools.core.claude.target
import com.lilayam.dellservertools.core.voice.SpeechIn
import com.lilayam.dellservertools.core.voice.SpeechOut
import com.lilayam.dellservertools.core.voice.VoiceChat
import com.lilayam.dellservertools.core.voice.VoiceController
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.core.voice.VoiceState
import com.lilayam.dellservertools.voice.AndroidSpeechIn
import com.lilayam.dellservertools.voice.AndroidSpeechOut
import com.lilayam.dellservertools.voice.VoiceService
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A file being attached to the next message. */
data class Attachment(val key: String, val name: String, val size: Long, val sent: Long = 0,
                      val file: ChatFile? = null, val error: String? = null) {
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
    val speaking: Boolean = false,
    /** Speak mode is waiting for the microphone permission; the screen asks for it, then [ClaudeChatViewModel.micAnswered]. */
    val needsMic: Boolean = false,
    /** The PC's agent takes a permission mode per chat (1.3.0+): the mode picker shows. */
    val canPickMode: Boolean = false,
    /** A mode just picked, shown until the PC's `mode` event (after [pendingAfter]) confirms it. */
    val pendingMode: PermissionMode? = null,
    val pendingAfter: Long = 0,
    /** The PC keeps several sessions per folder next to Remote Control (agent 1.4.0+): the sessions list shows. */
    val hasSessions: Boolean = false,
    /** "+" was tapped in a chat with messages: asking before a new session starts. */
    val confirmNew: Boolean = false,
    /** Sessions can move to Remote Control (agent 1.5.0+): the button shows. */
    val canMoveToRemoteControl: Boolean = false,
    /** Claude's replies take emoji reactions (agent 1.6.3+): long-pressing a reply offers them. */
    val canReact: Boolean = false,
    /** The Remote Control button was tapped: asking before this chat's conversation moves there. */
    val confirmMove: Boolean = false,
    /** Sessions can be renamed (agent 1.6.0+): the menu item and the list's rename button show. */
    val canRename: Boolean = false,
    /** Rename was picked in the menu: asking for this chat's new name. */
    val confirmRename: Boolean = false,
    /** This chat's conversation moved to Remote Control: the screen goes back to the PC. */
    val movedToRemoteControl: Boolean = false,
    /** Opening this conversation failed because Remote Control uses it: offering to move it into the app. */
    val takeOverOffer: String? = null,
    val voice: VoiceState = VoiceState(),
    /** The helpers sheet is open (the strip above the message box, the menu's Helpers). */
    val helpersOpen: Boolean = false,
    /** "What should Claude call you?" for speak mode's news lead-in; kept on the phone only. */
    val callName: String = "",
    val message: String? = null,
) {
    /** The chat's permission mode as the screen shows it. */
    val mode: PermissionMode get() = pendingMode ?: chat?.permissionMode ?: PermissionMode.MANUAL
}

/** The phone's copy of each chat, in app-private files (history survives app restarts and lost connections). */
class FileChatCache(context: Context) : ChatCache {
    private val dir = File(context.filesDir, "claude-chats").apply { mkdirs() }

    private fun file(key: String) = File(dir, key.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    override fun load(key: String): CachedChat? = runCatching { CachedChat.fromJson(file(key).readText()) }.getOrNull()

    override fun save(key: String, chat: CachedChat) {
        val f = file(key)
        val tmp = File(f.path + ".tmp")
        runCatching {
            tmp.writeText(chat.toJson())
            tmp.renameTo(f)
        }
    }
}

/** In-app chat with Claude Code on a Linux PC, typed or spoken (linux-agent/API.md, "In-app chats"). */
class ClaudeChatViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(ClaudeChatUiState())
    val state: StateFlow<ClaudeChatUiState> = _state.asStateFlow()

    private var client: ClaudeHostClient? = null
    private var sync: ChatSync? = null
    private var syncJob: Job? = null
    private var voice: VoiceController? = null
    private val speakSettings by lazy { SpeakSettings(getApplication<Application>()) }

    init {
        _state.update { it.copy(callName = speakSettings.callName) }
    }

    /** Saves the name as typed (capped; trimmed when spoken, so a space inside it can still be typed). */
    fun setCallName(raw: String) {
        val capped = raw.take(com.lilayam.dellservertools.core.voice.VoiceName.MAX_LENGTH)
        _state.update { it.copy(callName = capped) }
        speakSettings.callName = capped
    }

    /** Mic taps made while the chat is still connecting: replayed once speak mode is up, never dropped. */
    private val earlyVoiceInputs = mutableListOf<VoiceInput>()
    private var voiceJob: Job? = null
    private var speechOut: SpeechOut? = null
    private val cache = FileChatCache(app)

    /** The sessions sheet of the open folder. */
    val sessions = SessionList(viewModelScope) { client }

    /** The helper log open on screen, if any (agent feature `helpers`). */
    val helperLog = HelperLogFollower(viewModelScope) { helper, after ->
        val c = client ?: throw IllegalStateException("Not connected to the PC.")
        val chat = _state.value.chat?.id ?: throw IllegalStateException("No chat open.")
        c.helperLog(chat, helper, after)
    }

    fun showHelpers() = _state.update { it.copy(helpersOpen = true) }

    fun hideHelpers() = _state.update { it.copy(helpersOpen = false) }

    /** Opens a helper's log (from the sheet, or a chat's "Ran 1 agent" line), over the sheet. */
    fun openHelperLog(id: String) = helperLog.open(id, _state.value.sync.view.helpers.firstOrNull { it.id == id })

    fun closeHelperLog() = helperLog.close()
    private val uploads = HashMap<String, Job>()

    /** Opens [target] in the folder (by default the chat used last), in speak mode with [speak]. */
    fun open(client: ClaudeHostClient, folder: String, speak: Boolean, target: ChatTarget = ChatTarget.Last) {
        val shown = this.client?.baseUrl == client.baseUrl && _state.value.folder == folder && sync != null
        val same = shown && (target == ChatTarget.Last || target == ChatTarget.Chat(_state.value.chat?.id ?: ""))
        this.client = client
        if (same) {
            if (speak != _state.value.speaking) if (speak) startSpeaking() else stopSpeaking()
            return
        }
        close()
        _state.value = ClaudeChatUiState(folder = folder, host = client.baseUrl.substringAfter("://").substringBefore(":"),
            connecting = true, steps = listOf(ConnectStep("Agent reached over Tailscale", false)))
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val info = client.info()
                    _state.update {
                        it.copy(canPickMode = info.hasPermissionMode && !ClaudeAssistant.isOneOff(folder),
                            hasSessions = info.hasSessions && !ClaudeAssistant.isOneOff(folder),
                            canMoveToRemoteControl = info.hasMoveToRemoteControl && !ClaudeAssistant.isReserved(folder), canRename = info.hasRenameSession,
                            canReact = info.hasReactions)
                    }
                    step(0, "Agent reached over Tailscale")
                    addStep("Starting Claude in ${ClaudeAssistant.place(folder)}")
                    client.startChat(folder, target)
                }
            }
            if (client !== this@ClaudeChatViewModel.client) return@launch
            result.onSuccess { chat ->
                step(1, "Claude is up in ${ClaudeAssistant.place(folder)}")
                attach(client, chat)
                if (speak || _state.value.speaking) startSpeaking()
            }.onFailure { e ->
                val rcHasIt = e is ClaudeApiException && e.code == "remote_control_session" && target is ChatTarget.Session
                _state.update { s ->
                    s.copy(connecting = false, error = describe(e),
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
        syncJob = viewModelScope.launch {
            launch {
                s.state.collectLatest { st ->
                    _state.update {
                        val confirmed = it.pendingMode != null &&
                            st.events.any { e -> e is ChatEvent.ModeChanged && e.seq > it.pendingAfter }
                        it.copy(sync = st, chat = st.chat ?: it.chat, pendingMode = if (confirmed) null else it.pendingMode)
                    }
                }
            }
        }
        s.start(viewModelScope)
    }

    /** "+": asks first when this chat has messages (it stays saved, reachable from the sessions list). */
    fun newChat() {
        val hasMessages = _state.value.sync.events.any { it is ChatEvent.User } || _state.value.sync.outgoing.isNotEmpty()
        if (hasMessages && !ClaudeAssistant.isOneOff(_state.value.folder)) _state.update { it.copy(confirmNew = true) } else startNewChat()
    }

    fun cancelNewChat() = _state.update { it.copy(confirmNew = false) }

    fun startNewChat() {
        val c = client ?: return
        _state.update { it.copy(confirmNew = false) }
        sessions.hide()
        open(c, _state.value.folder, _state.value.speaking, ChatTarget.New)
    }

    fun showSessions() = sessions.show(_state.value.folder)

    /** Switches to another session; the one left keeps going on the PC (and stays in the list). */
    fun openSession(s: ClaudeSession) {
        val c = client ?: return
        sessions.hide()
        open(c, _state.value.folder, _state.value.speaking, s.target())
    }

    /** The screen left after a move: the next open starts fresh (the chat lets go of its conversation on the PC). */
    fun leftAfterMove() {
        close()
        client = null
        _state.value = ClaudeChatUiState()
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

    /** From the sessions list or the header: Remote Control continues [s]; leaving the chat if it was this one. */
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

    /** From the menu: names this chat's session. */
    fun rename(title: String) {
        val chat = _state.value.chat ?: return
        val session = chat.session ?: return
        _state.update { it.copy(confirmRename = false) }
        rename(ClaudeSession(session, chat.title, chat.updated, false, chat.id, chat.running, chat.busy), title)
    }

    /** From the menu or the sessions list: names [s]; this chat's own title follows when it is this one. */
    fun rename(s: ClaudeSession, title: String) {
        sessions.rename(_state.value.folder, s, title, onFailed = { msg -> _state.update { it.copy(message = msg) } }) { t ->
            _state.update { st ->
                if (st.chat?.session == s.session) st.copy(chat = st.chat?.copy(title = t), message = "Renamed to \u201c$t\u201d.")
                else st
            }
        }
    }

    /** Moves Remote Control's conversation into the app (Remote Control stops). */
    fun takeOver() {
        val c = client ?: return
        val session = _state.value.takeOverOffer
        open(c, _state.value.folder, _state.value.speaking, ChatTarget.TakeOver(session))
    }

    fun dismissTakeOver() = _state.update { it.copy(takeOverOffer = null) }

    fun retryConnect() {
        val c = client ?: return
        val folder = _state.value.folder
        close()
        _state.value = ClaudeChatUiState(folder = folder)
        open(c, folder, false)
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
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { c.interrupt(chat) } }
                .onFailure { e -> _state.update { it.copy(message = "Couldn't stop Claude: ${describe(e)}") } }
        }
    }

    /** Switches the chat's permission mode (the Claude app's mode sheet); Claude follows at once, even mid-turn. */
    fun setPermissionMode(mode: PermissionMode) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        if (mode == _state.value.mode) return  // the PC logs no event for an unchanged mode
        _state.update { it.copy(pendingMode = mode, pendingAfter = it.sync.lastSeq) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { c.setPermissionMode(chat, mode) } }.onFailure { e ->
                _state.update { it.copy(pendingMode = null, message = "Couldn't change the mode: ${describe(e)}") }
            }
        }
    }

    fun answer(id: String, allow: Boolean) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { c.answerPermission(chat, id, allow) } }.onFailure { e ->
                val msg = if (e is ClaudeApiException && e.code == "already_answered") "That question was already answered."
                else "Couldn't answer: ${describe(e)}"
                _state.update { it.copy(message = msg) }
            }
        }
    }

    /**
     * Reacts to Claude's [reply] with [emoji]; the reply's own emoji again removes it. The `reaction` event the PC
     * logs shows it (on every phone); 👍/👎 on the latest reply also answers Claude.
     */
    fun react(reply: ChatItem.Reply, emoji: String) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        val seq = reply.seq ?: return
        if (!_state.value.canReact) return
        val next = if (reply.reaction == emoji) null else emoji
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { c.react(chat, seq, next) } }
                .onFailure { e -> _state.update { it.copy(message = "Couldn't react: ${describe(e)}") } }
        }
    }

    // ------------------------------------------------------------------ attachments

    fun attach(uri: Uri) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        val resolver = getApplication<Application>().contentResolver
        val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cur ->
                if (cur.moveToFirst()) (cur.getString(0) ?: "file") to (if (cur.isNull(1)) -1L else cur.getLong(1))
                else "file" to -1L
            } ?: ("file" to -1L)
        val key = ChatSync.newId()
        _state.update { it.copy(attachments = it.attachments + Attachment(key, name, size)) }
        uploads[key] = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val total = if (size > 0) size else resolver.openInputStream(uri)?.use { it.skip(Long.MAX_VALUE) } ?: 0L
                    val uploader = ChatUploader({ ch, id, n, off, tot, b, len -> c.uploadChunk(ch, id, n, off, tot, b, len) })
                    uploader.upload(chat, name, total, { offset ->
                        val input = resolver.openInputStream(uri) ?: throw IOException("can't open $name")
                        var skipped = 0L
                        while (skipped < offset) {
                            val n = input.skip(offset - skipped)
                            if (n <= 0) break
                            skipped += n
                        }
                        input
                    }, uploadId = key, progress = { sent ->
                        _state.update { s -> s.copy(attachments = s.attachments.map { if (it.key == key) it.copy(sent = sent, size = total) else it }) }
                    })
                }
            }
            result.onSuccess { f ->
                _state.update { s -> s.copy(attachments = s.attachments.map { if (it.key == key) it.copy(file = f, sent = f.size, size = f.size) else it }) }
            }.onFailure { e ->
                _state.update { s -> s.copy(attachments = s.attachments.map { if (it.key == key) it.copy(error = describe(e)) else it }) }
            }
        }
    }

    fun removeAttachment(key: String) {
        uploads.remove(key)?.cancel()
        _state.update { s -> s.copy(attachments = s.attachments.filterNot { it.key == key }) }
    }

    /** Downloads a chat file into the app's cache (resuming a partial one), then hands it to [then]. */
    fun download(file: ChatFile, then: (File) -> Unit) {
        val c = client ?: return
        val chat = sync?.chatId ?: return
        if (file.fileId in _state.value.downloads) return
        val dir = File(getApplication<Application>().cacheDir, "claude-files/${file.fileId}").apply { mkdirs() }
        val dest = File(dir, file.name.replace('/', '_'))
        if (dest.length() == file.size && file.size > 0) {
            then(dest)
            return
        }
        _state.update { it.copy(downloads = it.downloads + (file.fileId to 0L)) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val part = File(dir, dest.name + ".part")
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
                    part.renameTo(dest)
                    dest
                }
            }
            _state.update { it.copy(downloads = it.downloads - file.fileId) }
            result.onSuccess(then).onFailure { e -> _state.update { it.copy(message = "Couldn't download ${file.name}: ${describe(e)}") } }
        }
    }

    // ------------------------------------------------------------------ speak mode

    fun startSpeaking() {
        if (voice != null) {
            _state.update { it.copy(speaking = true) }
            return
        }
        if (sync == null) {  // still connecting: open() starts speaking once the chat is up
            _state.update { it.copy(speaking = true) }
            return
        }
        // Nothing touches the mic before the permission is granted: on Android 14 a microphone foreground service
        // started without it throws and takes the app down (both the chat's mic button and a folder's SPEAK did).
        if (!micGranted(getApplication())) {
            _state.update { it.copy(speaking = true, needsMic = true) }
            return
        }
        startVoice()
    }

    /** The answer to the screen's mic permission request. */
    fun micAnswered(granted: Boolean) {
        if (!_state.value.needsMic) return
        _state.update { it.copy(needsMic = false) }
        if (!_state.value.speaking) return
        if (granted) {
            startVoice()
        } else {
            stopSpeaking()
            _state.update {
                it.copy(message = "Speak mode needs the microphone. Allow it for this app in the phone's settings, or keep typing.")
            }
        }
    }

    private fun startVoice() {
        if (voice != null || sync == null) return
        val (input, output) = speechFactory(getApplication())
        speechOut = output
        val v = VoiceController(input, output, object : VoiceChat {
            override fun sendVoice(text: String): String = sync!!.enqueue(text, voice = true).id
            override fun interrupt() = this@ClaudeChatViewModel.interrupt()
            override fun answer(id: String, allow: Boolean) = this@ClaudeChatViewModel.answer(id, allow)
        }, later = { ms, block ->
            // Wait off the main looper, then act on it: engines want the main thread, and a delay posted to the
            // main looper never fires under Robolectric's paused clock, so the mic would never open in tests.
            viewModelScope.launch { withContext(Dispatchers.Default) { delay(ms) }; block() }
        }, timer = { ms, block ->
            viewModelScope.launch { withContext(Dispatchers.Default) { delay(ms) }; block() }
        }, endpointTimer = { ms, block ->
            viewModelScope.launch { withContext(Dispatchers.Default) { delay(ms) }; block() }
        }, settleMs = VoiceController.REPLY_SETTLE_MS,
            route = com.lilayam.dellservertools.voice.AndroidCommunicationRoute(getApplication()),
            clock = android.os.SystemClock::elapsedRealtime,
            callName = { _state.value.callName })
        v.seed(_state.value.sync.events)
        voice = v
        com.lilayam.dellservertools.voice.SpeakModeActive.on = true
        voiceJob = viewModelScope.launch { v.state.collectLatest { vs -> _state.update { it.copy(voice = vs) } } }
        // An open question waiting already is asked out loud.
        _state.value.sync.view.openPermission?.let { p ->
            v.input(VoiceInput.PermissionAsked(com.lilayam.dellservertools.core.voice.VoiceQuestion(p.id, p.tool, p.summary)))
        }
        earlyVoiceInputs.toList().also { earlyVoiceInputs.clear() }.forEach(v::input)
        VoiceService.onMediaButton = { v.input(VoiceInput.CutIn) }
        if (startService) VoiceService.start(getApplication())
        _state.update { it.copy(speaking = true) }
    }

    fun stopSpeaking() {
        earlyVoiceInputs.clear()
        com.lilayam.dellservertools.voice.SpeakModeActive.on = false
        voice?.close()
        voice = null
        (speechOut as? AndroidSpeechOut)?.shutdown()
        speechOut = null
        voiceJob?.cancel()
        voiceJob = null
        VoiceService.onMediaButton = null
        if (startService) VoiceService.stop(getApplication())
        _state.update { it.copy(speaking = false, needsMic = false, voice = VoiceState()) }
    }

    fun voiceInput(i: VoiceInput) {
        val v = voice
        when {
            v != null -> v.input(i)
            _state.value.speaking && (i == VoiceInput.MicTapped || i == VoiceInput.MicPressed || i == VoiceInput.MicReleased) ->
                earlyVoiceInputs += i
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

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

    override fun onCleared() {
        close()
        super.onCleared()
    }

    /** The sentence the screen shows; what caused it also goes to the app's log. */
    private fun describe(e: Throwable): String = describeText(e).also { AppLog.shown("claude-chat", it, e) }

    private fun describeText(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            e is ClaudeApiException -> when (e.code) {
                "not_in_app" -> "This folder is in Remote Control mode. Switch it to In-app on its card first."
                "too_many_chats" -> e.message ?: "Too many chats are running on the PC."
                "remote_control_session" -> e.message ?: "Remote Control is using this conversation."
                "unknown_chat", "unknown_session" -> e.message ?: "This session no longer exists on the PC."
                "not_trusted" -> e.message ?: "Claude hasn't been trusted in this folder yet."
                "unknown_device", "bad_signature", "unsigned" -> "This PC doesn't know this phone any more. Pair again."
                else -> e.userMessage()
            }
            causes.any { it is UnknownHostException || it is ConnectException } ->
                "Can't reach the PC. Is Tailscale on (here and on the PC), and is the agent running?"
            causes.any { it is SocketTimeoutException } -> "The PC didn't answer in time."
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    companion object {
        /** The speech engines; tests replace them with scripted ones. */
        @Volatile
        var speechFactory: (Application) -> Pair<SpeechIn, SpeechOut> = { app ->
            AndroidSpeechIn(app) to AndroidSpeechOut(app)
        }

        /** Whether the app may use the mic; tests decide it themselves. */
        @Volatile
        var micGranted: (Context) -> Boolean = { c ->
            ContextCompat.checkSelfPermission(c, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        }

        /** Answers the mic permission request instead of the system dialog, in tests. Null: the real dialog. */
        @Volatile
        var askMicForTests: (() -> Boolean)? = null

        /** Off in Robolectric tests, which can't run a foreground service. */
        @Volatile
        var startService: Boolean = true
    }
}
