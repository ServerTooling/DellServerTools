package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.claude.ClaudeActionResult
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeDefaults
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeHostInfo
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.ClaudeStats
import com.lilayam.dellservertools.core.claude.ClaudeUsage
import com.lilayam.dellservertools.core.claude.DeckInputs
import com.lilayam.dellservertools.core.claude.FolderPrefsWatch
import com.lilayam.dellservertools.core.claude.ClaudeUpdateCheck
import com.lilayam.dellservertools.core.claude.LiveSessionsWatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ClaudeHostUiState(
    val loading: Boolean = false,
    val error: String? = null,
    /** This computer must pair again (revoked, or the PC's devices were reset). */
    val needsPairing: Boolean = false,
    val info: ClaudeHostInfo? = null,
    val folders: List<ClaudeFolder> = emptyList(),
    val defaults: ClaudeDefaults? = null,
    /** Folders with an action in flight. */
    val busy: Set<String> = emptySet(),
    /** The last action's output, per folder. */
    val output: Map<String, String> = emptyMap(),
    /** Folders whose output box holds the log, so a second click on Log folds it away. */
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
    /** In-app chats per folder (agent 1.4.0+); empty from an older agent. */
    val chats: Map<String, List<ClaudeChatInfo>> = emptyMap(),
    val updateStatus: String? = null,
)

/**
 * A Linux PC's Benchyard Agent: its folders and their Remote Control sessions (the Control Deck), host health, folder
 * disk use and worktrees, creating folders and the agent's own update. A port of the Android `ClaudeHostViewModel`.
 */
class ClaudeHostController(
    private val scope: CoroutineScope,
    private val restartFirstWaitMs: Long = 3_000,
    private val restartPollMs: Long = 2_000,
    private val restartTimeoutMs: Long = 60_000,
) {
    private val _state = MutableStateFlow(ClaudeHostUiState())
    val state: StateFlow<ClaudeHostUiState> = _state.asStateFlow()

    @Volatile
    private var client: ClaudeHostClient? = null
    private var autoRefresh: Job? = null

    /** A folder's sessions list, opened from its card. */
    val sessions = ClaudeSessionList(scope) { client }.also { it.onRemoteControlStopped = { reload() } }

    /** The "Needs you" panel: live sessions waiting for an answer (agents with `session_state`). */
    val live = LiveSessionsWatch(scope) { client }

    /** Which folders are shown and pinned (agents with `folder_prefs`), kept on the PC so every device agrees. */
    val prefs = FolderPrefsWatch(scope) { client }

    /** What the Now and Folders pages are made from. */
    fun inputs(): DeckInputs = _state.value.let { DeckInputs(it.folders, it.chats, live.state.value) }

    /** The Home assistant's connections view. */
    val connections = com.lilayam.dellservertools.core.claude.AssistantConnections(scope) { client }

    fun open(client: ClaudeHostClient) {
        this.client = client
        _state.value = ClaudeHostUiState(loading = true)
        live.clear()
        reload()
    }

    /** Like the Control Deck page: refresh every [periodMs] while shown (on the controller's real-thread scope). */
    fun startAutoRefresh(periodMs: Long = 30_000) {
        autoRefresh?.cancel()
        autoRefresh = scope.launch {
            while (isActive) {
                delay(periodMs)
                poll()
            }
        }
    }

    private val reloads = java.util.concurrent.atomic.AtomicLong()

    fun reload() {
        val c = client ?: return
        // Reloads overlap (opening, Refresh, after an action); an older one finishing last must not put back what a
        // newer one already replaced, such as an API key the PC has just reported.
        val gen = reloads.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val info = c.info()
                // Best effort: the cards still show without the chats.
                // A failed read is null, not empty: an empty list would make Chat ask "start a session?" wrongly.
                val chats = if (info.hasSessions) runCatching { c.chats() }.getOrNull() else emptyList()
                Triple(info, c.folders(), chats?.groupBy { it.folder })
            }
            if (c !== client || gen != reloads.get()) return@launch
            result.onSuccess { (info, folders, chats) ->
                _state.update {
                    it.copy(loading = false, error = null, needsPairing = false, info = info, folders = folders.folders,
                        defaults = folders.defaults, chats = chats ?: it.chats)
                }
                live.refresh(info)
                prefs.refresh(info, ::inputs)
                if (info.hasAssistant) connections.peek()
            }.onFailure(::fail)
        }
        refreshStats()
        refreshUsage()
    }

    /** Claude use gauges. Best effort like [refreshStats]: an older agent answers 404 and they stay hidden. */
    private fun refreshUsage() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.usage() }
            if (c !== client) return@launch
            result.onSuccess { u -> _state.update { it.copy(usage = u) } }
        }
    }

    /** Host health. Best effort: it never turns the screen into an error, it just isn't shown. */
    private fun refreshStats() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.stats() }
            if (c !== client) return@launch
            result.onSuccess { s -> _state.update { it.copy(stats = s) } }
        }
    }

    /** Refreshes the folders; leaves folders with an action in flight as they are. */
    fun poll() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.folders() }
            if (c !== client) return@launch
            result.onSuccess { f ->
                _state.update { s ->
                    val kept = f.folders.map { new -> if (new.name in s.busy) s.folders.firstOrNull { it.name == new.name } ?: new else new }
                    s.copy(error = null, folders = kept, defaults = f.defaults)
                }
                live.refresh(_state.value.info)
                prefs.refresh(_state.value.info, ::inputs)
            }.onFailure(::fail)
        }
        refreshStats()
        refreshUsage()
        refreshChats()
    }

    /** Re-reads the in-app chats, so Now's "2 helpers running" and busy chats don't go stale; a failed read keeps them. */
    private fun refreshChats() {
        val c = client ?: return
        if (_state.value.info?.hasSessions != true) return
        scope.launch(Dispatchers.IO) {
            val chats = runCatching { c.chats() }.getOrNull() ?: return@launch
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

    fun setAutostart(folder: String, on: Boolean) {
        // Shown at once; a failure puts the folder back as the agent reports it.
        _state.update { s -> s.copy(folders = s.folders.map { if (it.name == folder) it.copy(autostart = on) else it }) }
        act(folder) { it.setAutostart(folder, on) }
    }

    /** Remote Control or in-app chats for [folder] (agents before 1.4.0); [then] runs once the PC has switched. */
    fun setMode(folder: String, mode: ClaudeMode, then: () -> Unit = {}) = act(folder, then) { it.setMode(folder, mode) }

    private fun act(folder: String, then: () -> Unit = {}, isLog: Boolean = false, call: (ClaudeHostClient) -> ClaudeActionResult) {
        val c = client ?: return
        var started = false
        _state.update { if (folder in it.busy) it else it.copy(busy = it.busy + folder).also { started = true } }
        if (!started) return
        scope.launch(Dispatchers.IO) {
            val result = runCatching { call(c) }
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
                    it.copy(busy = it.busy - folder, output = it.output + (folder to "ERR: ${ClaudeErrors.describe(e)}"),
                        logShown = it.logShown - folder)
                }
                if (e is ClaudeApiException && e.httpStatus == 401) fail(e) else poll()
            }
        }
    }

    /** Clones `owner/repo` ([clone]) or makes a new empty git folder, under ~/repos on the PC. */
    fun create(value: String, clone: Boolean) {
        val c = client ?: return
        _state.update { it.copy(creating = true, createOutput = null, createError = null) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { if (clone) c.clone(value.trim()) else c.newFolder(value.trim()) }
            if (c !== client) return@launch
            result.onSuccess { r ->
                _state.update { s ->
                    s.copy(creating = false, createOutput = r.output + "\nOpen it from Folders and press Start to begin a Remote Control session.",
                        folders = s.folders.withStatus(r.status).sortedBy { it.name })
                }
                // The PC starts a folder made here shown; read that back.
                prefs.refresh(_state.value.info, ::inputs)
            }.onFailure { e -> _state.update { it.copy(creating = false, createError = ClaudeErrors.describe(e)) } }
        }
    }

    fun checkUpdate() {
        val c = client ?: return
        _state.update { it.copy(updateStatus = "Checking…") }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.checkUpdate() }
            if (c !== client) return@launch
            result.onSuccess { u ->
                _state.update {
                    it.copy(update = u, updateStatus = if (u.available) "Agent ${u.latest} is available." else "Agent ${u.current} is up to date.")
                }
            }.onFailure { e -> _state.update { it.copy(updateStatus = "Couldn't check for updates: ${ClaudeErrors.describe(e)}") } }
        }
    }

    fun update() {
        val c = client ?: return
        _state.update { it.copy(updating = true, updateStatus = "Updating…") }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.update() }
            if (c !== client) return@launch
            result.onSuccess { r ->
                _state.update { it.copy(updating = r.updated, updateStatus = r.output, update = null) }
                if (r.updated) {
                    // The agent restarts a couple of seconds after answering: keep asking until the new version answers.
                    val back = waitForVersion(c, r.to)
                    if (c !== client) return@launch
                    _state.update {
                        it.copy(updating = false, updateStatus = if (back) "Now running agent ${r.to}."
                        else "Updated to ${r.to}, but the agent hasn't answered yet. Refresh in a moment.")
                    }
                    reload()
                }
            }.onFailure { e -> _state.update { it.copy(updating = false, updateStatus = "Update failed: ${ClaudeErrors.describe(e)}") } }
        }
    }

    private suspend fun waitForVersion(c: ClaudeHostClient, version: String): Boolean {
        delay(restartFirstWaitMs)
        val deadline = System.currentTimeMillis() + restartTimeoutMs
        while (true) {
            if (runCatching { c.info().agentVersion }.getOrNull() == version) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(restartPollMs)
        }
    }

    private fun fail(e: Throwable) {
        _state.update { it.copy(loading = false, error = ClaudeErrors.describe(e), needsPairing = ClaudeErrors.needsPairing(e)) }
    }

    private fun List<ClaudeFolder>.withStatus(f: ClaudeFolder): List<ClaudeFolder> =
        if (any { it.name == f.name }) map { if (it.name == f.name) f else it } else this + f
}
