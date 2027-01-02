package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.logs.AppLog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lilayam.dellservertools.core.claude.ClaudeActionResult
import com.lilayam.dellservertools.core.claude.AssistantConnections
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeDefaults
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeHostInfo
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.ClaudeStats
import com.lilayam.dellservertools.core.claude.ClaudeUsage
import com.lilayam.dellservertools.core.claude.DeckInputs
import com.lilayam.dellservertools.core.claude.DeckNavigator
import com.lilayam.dellservertools.core.claude.FolderPrefsWatch
import com.lilayam.dellservertools.core.claude.ClaudeUpdateCheck
import com.lilayam.dellservertools.core.claude.LiveSessionsWatch
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ClaudeHostUiState(
    val loading: Boolean = false,
    val error: String? = null,
    /** The phone must pair again (revoked, or the PC's devices were reset). */
    val needsPairing: Boolean = false,
    val info: ClaudeHostInfo? = null,
    val folders: List<ClaudeFolder> = emptyList(),
    val defaults: ClaudeDefaults? = null,
    /** Folders with an action in flight. */
    val busy: Set<String> = emptySet(),
    /** The last action's output, per folder (the page's per-card output box). */
    val output: Map<String, String> = emptyMap(),
    /** Folders whose output box holds the log, so a second tap on Log folds it away. */
    val logShown: Set<String> = emptySet(),
    val creating: Boolean = false,
    val createOutput: String? = null,
    val createError: String? = null,
    val update: ClaudeUpdateCheck? = null,
    val updating: Boolean = false,
    /** Host health; null until read, or when the agent is too old to report it. */
    val stats: ClaudeStats? = null,
    /** Estimated 5-hour/7-day Claude use (`/api/v1/usage`); null until read, or when the agent has no such call. */
    val usage: ClaudeUsage? = null,
    /** In-app chats per folder (agent 1.4.0+, sessions next to Remote Control); empty from an older agent. */
    val chats: Map<String, List<ClaudeChatInfo>> = emptyMap(),
    /** The last update check's or update's result, shown under the button (a snackbar can hide behind the nav bar). */
    val updateStatus: String? = null,
    val message: String? = null,
)

/** A Linux PC's Benchyard Agent: its folders and their Remote Control sessions, as the Control Deck page had them. */
class ClaudeHostViewModel : ViewModel() {
    private val _state = MutableStateFlow(ClaudeHostUiState())
    val state: StateFlow<ClaudeHostUiState> = _state.asStateFlow()

    private var client: ClaudeHostClient? = null

    /** A folder's sessions sheet, opened from its card. */
    val sessions = SessionList(viewModelScope) { client }.also { it.onRemoteControlStopped = { reload() } }

    /** The "Needs you" panel: live sessions waiting for an answer (agents with `session_state`). */
    val live = LiveSessionsWatch(viewModelScope) { client }

    /** Where the user is on the deck: it outlives the screen, so a chat or Builds opened from a folder comes back to it. */
    val nav = DeckNavigator()

    /** Which folders are shown and pinned (agents with `folder_prefs`), kept on the PC so every device agrees. */
    val prefs = FolderPrefsWatch(viewModelScope) { client }

    /** What the Now and Folders pages are made from. */
    fun inputs(): DeckInputs = _state.value.let { DeckInputs(it.folders, it.chats, live.state.value) }

    /** The Home assistant's connections view. */
    val connections = AssistantConnections(viewModelScope) { client }

    /** The Builds screen: specs to approve, and the builds started from them. */
    val builds = com.lilayam.dellservertools.core.claude.ClaudeBuilds(viewModelScope)

    fun open(client: ClaudeHostClient) {
        // Coming back to the same PC keeps what's shown, unless it failed (e.g. it was just paired again).
        if (this.client?.baseUrl == client.baseUrl && _state.value.info != null && _state.value.error == null) {
            this.client = client
            // The kept list is from the last visit: read it again so the deck shows (and marks seen) what is now.
            live.refresh(_state.value.info)
            refreshChats()
            prefs.refresh(_state.value.info, ::inputs)
            return
        }
        this.client = client
        nav.reset()
        _state.value = ClaudeHostUiState(loading = true)
        live.clear()
        reload()
    }

    fun reload() {
        val c = client ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val info = c.info()
                    // Best effort: the cards still show without the chats (only "open the last session" needs them).
                    // A failed read is null, not empty: an empty list would make Chat ask "start a session?" wrongly.
                    val chats = if (info.hasSessions) runCatching { c.chats() }.getOrNull() else emptyList()
                    Triple(info, c.folders(), chats?.groupBy { it.folder })
                }
            }
            if (c !== client) return@launch
            result.onSuccess { (info, folders, chats) ->
                _state.update {
                    it.copy(loading = false, error = null, needsPairing = false, info = info, folders = folders.folders,
                        defaults = folders.defaults, chats = chats ?: it.chats)
                }
                live.refresh(info)
                prefs.refresh(info, ::inputs)
                if (info.hasAssistant) connections.peek()
            }.onFailure { e -> fail(e) }
        }
        refreshStats()
        refreshUsage()
    }

    /** Claude use gauges. Best effort like [refreshStats]: an older agent answers 404 and they stay hidden. */
    private fun refreshUsage() {
        val c = client ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.usage() } }
            if (c !== client) return@launch
            result.onSuccess { u -> _state.update { it.copy(usage = u) } }
        }
    }

    /** Host health. Best effort: it never turns the screen into an error, it just isn't shown. */
    private fun refreshStats() {
        val c = client ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.stats() } }
            if (c !== client) return@launch
            result.onSuccess { s -> _state.update { it.copy(stats = s) } }
        }
    }

    /** Refreshes the folders for the auto-refresh; leaves folders with an action in flight as they are. */
    fun poll() {
        val c = client ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.folders() } }
            if (c !== client) return@launch
            result.onSuccess { f ->
                _state.update { s ->
                    val kept = f.folders.map { new -> if (new.name in s.busy) s.folders.firstOrNull { it.name == new.name } ?: new else new }
                    s.copy(error = null, folders = kept, defaults = f.defaults)
                }
                live.refresh(_state.value.info)
                prefs.refresh(_state.value.info, ::inputs)
            }.onFailure { e -> fail(e) }
        }
        refreshStats()
        refreshUsage()
        refreshChats()
    }

    /** Re-reads the in-app chats (a chat opened or archived elsewhere); a failed read keeps the list shown. */
    private fun refreshChats() {
        val c = client ?: return
        if (_state.value.info?.hasSessions != true) return
        viewModelScope.launch {
            val chats = withContext(Dispatchers.IO) { runCatching { c.chats() }.getOrNull() } ?: return@launch
            if (c !== client) return@launch
            _state.update { it.copy(chats = chats.groupBy { ch -> ch.folder }) }
        }
    }

    fun start(folder: String) = act(folder) { it.start(folder) }

    fun restart(folder: String) = act(folder) { it.restart(folder) }

    fun stop(folder: String) = act(folder) { it.stop(folder) }

    fun log(folder: String) {
        if (folder in _state.value.logShown) {
            _state.update { it.copy(output = it.output - folder, logShown = it.logShown - folder) }
            return
        }
        act(folder, isLog = true) { it.log(folder) }
    }

    fun sendKey(folder: String, key: ClaudeKey) = act(folder) { it.sendKey(folder, key) }

    /** Records the user's yes to Claude's trust question for [folder]; [then] runs once the PC has it (opens the chat). */
    fun trust(folder: String, then: () -> Unit) = act(folder, then) { it.trust(folder) }

    fun setAutostart(folder: String, on: Boolean) {
        // Show the new value at once; a failure puts the folder back as the agent reports it.
        _state.update { s -> s.copy(folders = s.folders.map { if (it.name == folder) it.copy(autostart = on) else it }) }
        act(folder) { it.setAutostart(folder, on) }
    }

    /** Remote Control or in-app chats for [folder]; [then] runs once the PC has switched. */
    fun setMode(folder: String, mode: ClaudeMode, then: () -> Unit = {}) = act(folder, then) { it.setMode(folder, mode) }

    private fun act(
        folder: String,
        then: () -> Unit = {},
        isLog: Boolean = false,
        call: (ClaudeHostClient) -> ClaudeActionResult,
    ) {
        val c = client ?: return
        if (folder in _state.value.busy) return
        _state.update { it.copy(busy = it.busy + folder) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { call(c) } }
            if (c !== client) return@launch
            result.onSuccess { r ->
                _state.update { s ->
                    s.copy(
                        busy = s.busy - folder, output = s.output + (folder to r.output),
                        logShown = if (isLog) s.logShown + folder else s.logShown - folder,
                        folders = s.folders.withStatus(r.status),
                    )
                }
                then()
            }.onFailure { e ->
                _state.update {
                    it.copy(busy = it.busy - folder, output = it.output + (folder to "ERR: ${describe(e)}"), logShown = it.logShown - folder)
                }
                if (e is ClaudeApiException && e.httpStatus == 401) fail(e) else poll()
            }
        }
    }

    /** Clones `owner/repo` ([clone]) or makes a new empty git folder, under ~/repos on the PC. */
    fun create(value: String, clone: Boolean) {
        val c = client ?: return
        _state.update { it.copy(creating = true, createOutput = null, createError = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { if (clone) c.clone(value) else c.newFolder(value) } }
            if (c !== client) return@launch
            result.onSuccess { r ->
                _state.update { s ->
                    s.copy(creating = false, createOutput = r.output + "\nOpen it from Folders: Chat starts a session in the app, Start starts Remote Control.",
                        folders = s.folders.withStatus(r.status).sortedBy { it.name })
                }
                // The PC starts a folder made here shown; read that back.
                prefs.refresh(_state.value.info, ::inputs)
            }.onFailure { e -> _state.update { it.copy(creating = false, createError = describe(e)) } }
        }
    }

    fun checkUpdate() {
        val c = client ?: return
        _state.update { it.copy(updateStatus = "Checking…") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.checkUpdate() } }
            if (c !== client) return@launch
            result.onSuccess { u ->
                _state.update {
                    it.copy(update = u, updateStatus = if (u.available) "Agent ${u.latest} is available." else "Agent ${u.current} is up to date.")
                }
            }.onFailure { e -> _state.update { it.copy(updateStatus = "Couldn't check for updates: ${describe(e)}") } }
        }
    }

    fun update() {
        val c = client ?: return
        _state.update { it.copy(updating = true, updateStatus = "Updating…") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.update() } }
            // Coming back to the screen (rotation, the app recreated) hands in a new client for the same PC: the update
            // still has to finish here, or the button stays on "Restarting…" for good.
            if (!samePc(c)) return@launch
            result.onSuccess { r ->
                _state.update { it.copy(updating = r.updated, updateStatus = r.output, update = null) }
                if (r.updated) {
                    // The agent restarts a couple of seconds after answering, sometimes more: keep asking until the
                    // new version answers, so the header doesn't show the old one. (Waited off the main thread:
                    // real time, not the UI clock.)
                    val back = withContext(Dispatchers.IO) { waitForVersion(c, r.to) }
                    if (!samePc(c)) return@launch
                    _state.update {
                        it.copy(
                            updating = false,
                            updateStatus = if (back) "Now running agent ${r.to}."
                            else "Updated to ${r.to}, but the agent hasn't answered yet. Refresh in a moment.",
                        )
                    }
                    reload()
                }
            }.onFailure { e -> _state.update { it.copy(updating = false, updateStatus = "Update failed: ${describe(e)}") } }
        }
    }

    private fun samePc(c: ClaudeHostClient) = client?.baseUrl == c.baseUrl

    /** True once the agent answers as [version]; false if it hasn't within [RESTART_TIMEOUT_MS]. */
    private suspend fun waitForVersion(c: ClaudeHostClient, version: String): Boolean {
        delay(RESTART_FIRST_WAIT_MS)
        val deadline = System.currentTimeMillis() + RESTART_TIMEOUT_MS
        while (true) {
            if (runCatching { c.info().agentVersion }.getOrNull() == version) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(RESTART_POLL_MS)
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun fail(e: Throwable) {
        val unpaired = e is ClaudeApiException && e.code in setOf("unknown_device", "bad_signature", "unsigned")
        _state.update { it.copy(loading = false, error = describe(e), needsPairing = unpaired) }
    }

    private fun List<ClaudeFolder>.withStatus(f: ClaudeFolder): List<ClaudeFolder> =
        if (any { it.name == f.name }) map { if (it.name == f.name) f else it } else this + f

    /** The sentence the screen shows; what caused it also goes to the app's log. */
    private fun describe(e: Throwable): String = describeText(e).also { AppLog.shown("claude", it, e) }

    private fun describeText(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            e is ClaudeApiException -> when (e.code) {
                "unknown_device", "bad_signature", "unsigned" ->
                    "This PC doesn't know this phone any more. Edit the PC and pair again (benchyard-agent pair)."
                "skew" -> "This phone's clock is more than a minute off the PC's. Set both to automatic time."
                "forbidden" -> "The PC refused this phone's Tailscale account. Sign in to Tailscale as the PC's owner."
                "not_trusted" -> "Claude hasn't been trusted in this folder yet. Start Remote Control once and answer its trust " +
                    "question (or open Claude there on the PC), then switch."
                "trust_failed" -> e.message ?: "The PC couldn't save that answer. Try again."
                else -> e.userMessage()
            }
            causes.any { it is UnknownHostException || it is ConnectException } ->
                "Can't reach the PC. Is Tailscale on (here and on the PC), and is the agent running?"
            causes.any { it is SocketTimeoutException } -> "The PC didn't answer in time."
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    private companion object {
        const val RESTART_FIRST_WAIT_MS = 3_000L
        const val RESTART_POLL_MS = 2_000L
        const val RESTART_TIMEOUT_MS = 60_000L
    }
}
