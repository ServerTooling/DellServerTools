package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeMemory
import com.lilayam.dellservertools.core.claude.MemoryDraft
import com.lilayam.dellservertools.core.claude.MemoryErrors
import com.lilayam.dellservertools.core.claude.MemoryRules
import com.lilayam.dellservertools.core.claude.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/** Which part of the Memory screen shows: the list, one memory, or the add/edit form ([name] null = a new one). */
sealed interface MemoryPane {
    data object Browse : MemoryPane
    data class Detail(val name: String) : MemoryPane
    data class Form(val name: String?) : MemoryPane
}

/** Quick capture's progress. */
sealed interface CaptureStatus {
    data object Idle : CaptureStatus
    data object Saving : CaptureStatus
    data class Saved(val name: String) : CaptureStatus
    data class Failed(val message: String) : CaptureStatus
}

data class MemoryUiState(
    val loading: Boolean = false,
    val error: String? = null,
    val memories: List<ClaudeMemory> = emptyList(),
    val query: String = "",
    val pane: MemoryPane = MemoryPane.Browse,
    /** The memory in [MemoryPane.Detail] / [MemoryPane.Form], with its body; null while it loads. */
    val current: ClaudeMemory? = null,
    val busy: Boolean = false,
    val actionError: String? = null,
    val capture: CaptureStatus = CaptureStatus.Idle,
)

/** The assistant's memory on a Linux PC (agent feature `memory`); a port of the Android `MemoryViewModel`. */
class MemoryController(private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(MemoryUiState())
    val state: StateFlow<MemoryUiState> = _state.asStateFlow()

    @Volatile
    private var client: ClaudeHostClient? = null

    /**
     * Bumped by every [open], which resets the state. Replies to requests made before it are dropped, checked inside
     * the state update so a reply can't slip in between the check and a reset on another thread and leave the new
     * screen's `loading`/`busy` wrong. Requests read it before the client, which [open] sets first.
     */
    private val epoch = AtomicInteger()

    /** Bumped by every capture and by [clearCapture], so a reply to a cancelled capture never lands in a later one. */
    private val captureSeq = AtomicInteger()

    fun open(client: ClaudeHostClient) {
        this.client = client
        epoch.incrementAndGet()
        _state.value = MemoryUiState()
        reload()
    }

    /** Applies [f] unless [open] ran since generation [gen] started; true when it applied. */
    private fun settle(gen: Int, f: (MemoryUiState) -> MemoryUiState): Boolean {
        var applied = false
        _state.update { if (gen == epoch.get()) f(it).also { applied = true } else it.also { applied = false } }
        return applied
    }

    /** Back inside the screen, one step towards the list. False when the list is showing (the screen goes back). */
    fun back(): Boolean {
        val pane = _state.value.pane
        if (pane == MemoryPane.Browse) return false
        _state.update {
            if (pane is MemoryPane.Form && pane.name != null) it.copy(pane = MemoryPane.Detail(pane.name), actionError = null)
            else it.copy(pane = MemoryPane.Browse, current = null, actionError = null)
        }
        return true
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun reload() {
        val gen = epoch.get()
        val c = client ?: return
        _state.update { it.copy(loading = true) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.memories() }
            result.onSuccess { list -> settle(gen) { it.copy(loading = false, error = null, memories = list) } }
                .onFailure { e -> settle(gen) { it.copy(loading = false, error = describe(e)) } }
        }
    }

    fun show(name: String) {
        val gen = epoch.get()
        val c = client ?: return
        _state.update { it.copy(pane = MemoryPane.Detail(name), current = null, actionError = null) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.memory(name) }
            result.onSuccess { m -> settle(gen) { if (it.pane == MemoryPane.Detail(name)) it.copy(current = m) else it } }
                .onFailure { e ->
                    if (settle(gen) { it.copy(actionError = describe(e)) } && e is ClaudeApiException && e.httpStatus == 404) reload()
                }
        }
    }

    fun edit(name: String?) = _state.update { it.copy(pane = MemoryPane.Form(name), actionError = null) }

    /** Saves the form: a new memory is added (409 when the name is taken), an existing one replaced. */
    fun save(draft: MemoryDraft, isNew: Boolean) {
        val gen = epoch.get()
        val c = client ?: return
        MemoryRules.error(draft)?.let { msg -> _state.update { it.copy(actionError = msg) }; return }
        _state.update { it.copy(busy = true, actionError = null) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { if (isNew) c.addMemory(draft) else c.replaceMemory(draft) }
            result.onSuccess { m ->
                settle(gen) {
                    it.copy(busy = false, pane = MemoryPane.Detail(m.name), current = m,
                        memories = (it.memories.filter { x -> x.name != m.name } + m.copy(body = null)).sortedBy { x -> x.name })
                }
            }.onFailure { e ->
                if (settle(gen) { it.copy(busy = false, actionError = describe(e)) } &&
                    e is ClaudeApiException && e.httpStatus == 404) reload()
            }
        }
    }

    fun delete(name: String) {
        val gen = epoch.get()
        val c = client ?: return
        _state.update { it.copy(busy = true, actionError = null) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.deleteMemory(name) }
            result.onSuccess {
                settle(gen) {
                    it.copy(busy = false, pane = MemoryPane.Browse, current = null, memories = it.memories.filter { m -> m.name != name })
                }
            }.onFailure { e ->
                if (settle(gen) { it.copy(busy = false, actionError = describe(e)) } &&
                    e is ClaudeApiException && e.httpStatus == 404) reload()
            }
        }
    }

    /** Quick capture: saves [text] as a new memory named from it, on [client]'s PC. */
    fun capture(client: ClaudeHostClient, text: String, subject: String? = null) {
        if (_state.value.capture == CaptureStatus.Saving) return
        val seq = captureSeq.incrementAndGet()
        _state.update { it.copy(capture = CaptureStatus.Saving) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { client.remember(text, subject) }
            val status = result.fold({ CaptureStatus.Saved(it.name) }, { CaptureStatus.Failed(describe(it)) })
            _state.update { if (seq == captureSeq.get()) it.copy(capture = status) else it }
        }
    }

    /** Closes quick capture, also while it saves: that save's reply then no longer touches [MemoryUiState.capture]. */
    fun clearCapture() {
        captureSeq.incrementAndGet()
        _state.update { it.copy(capture = CaptureStatus.Idle) }
    }

    private fun describe(e: Throwable): String = when (e) {
        is ClaudeApiException -> MemoryErrors.describe(e).also { com.lilayam.dellservertools.core.logs.AppLog.shown("claude-memory", it, e) }
        is IllegalArgumentException -> e.message ?: "Nothing to remember."
        else -> ClaudeErrors.describe(e, "claude-memory")
    }
}
