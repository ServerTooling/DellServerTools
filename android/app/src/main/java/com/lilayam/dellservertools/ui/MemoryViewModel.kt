package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.logs.AppLog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeMemory
import com.lilayam.dellservertools.core.claude.MemoryDraft
import com.lilayam.dellservertools.core.claude.MemoryErrors
import com.lilayam.dellservertools.core.claude.MemoryRules
import com.lilayam.dellservertools.core.claude.remember
import java.net.ConnectException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Which part of the Memory screen shows: the list, one memory, or the add/edit form ([name] null = a new one). */
sealed interface MemoryPane {
    data object Browse : MemoryPane
    data class Detail(val name: String) : MemoryPane
    data class Form(val name: String?) : MemoryPane
}

/** Quick capture's progress; the text stays in the form until it is saved. */
sealed interface CaptureStatus {
    data object Idle : CaptureStatus
    data object Saving : CaptureStatus
    data class Saved(val name: String) : CaptureStatus
    data class Failed(val message: String) : CaptureStatus
}

data class MemoryUiState(
    val loading: Boolean = false,
    /** The list couldn't be read. */
    val error: String? = null,
    val memories: List<ClaudeMemory> = emptyList(),
    val query: String = "",
    val pane: MemoryPane = MemoryPane.Browse,
    /** The memory in [MemoryPane.Detail] / [MemoryPane.Form], with its body; null while it loads. */
    val current: ClaudeMemory? = null,
    val busy: Boolean = false,
    /** A failed read, save or delete, shown in the pane that did it. */
    val actionError: String? = null,
    val capture: CaptureStatus = CaptureStatus.Idle,
)

/** The assistant's memory on a Linux PC (agent feature `memory`): list, search, view, edit, add, delete and quick capture. */
class MemoryViewModel : ViewModel() {
    private val _state = MutableStateFlow(MemoryUiState())
    val state: StateFlow<MemoryUiState> = _state.asStateFlow()

    private var client: ClaudeHostClient? = null

    /**
     * Bumped when the screen switches to another PC (and its state is reset). Replies from an older PC are dropped by
     * this, not by client identity: reopening the same PC brings a new client object, and dropping the replies still
     * in flight then would leave `loading`/`busy` set for good. All of it is touched on the main thread only.
     */
    private var epoch = 0
    private var reloadJob: Job? = null

    /** Bumped by every capture and by [clearCapture], so a reply to a cancelled capture never lands in a later one. */
    private var captureSeq = 0

    fun open(client: ClaudeHostClient) {
        if (this.client?.baseUrl == client.baseUrl) {
            this.client = client
            if (_state.value.error == null && _state.value.memories.isNotEmpty()) return
        } else {
            this.client = client
            epoch++
            reloadJob?.cancel()
            _state.value = MemoryUiState()
        }
        reload()
    }

    /** Back inside the screen: one step towards the list. False when the list is showing (the screen goes back). */
    fun back(): Boolean {
        val pane = _state.value.pane
        if (pane == MemoryPane.Browse) return false
        // Leaving an edit goes back to the memory; everything else to the list.
        _state.update {
            if (pane is MemoryPane.Form && pane.name != null) it.copy(pane = MemoryPane.Detail(pane.name), actionError = null)
            else it.copy(pane = MemoryPane.Browse, current = null, actionError = null)
        }
        return true
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun reload() {
        val c = client ?: return
        // One list read at a time: a second one would clear `loading` when the first answers.
        if (reloadJob?.isActive == true) return
        val gen = epoch
        _state.update { it.copy(loading = true) }
        reloadJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.memories() } }
            if (gen != epoch) return@launch
            result.onSuccess { list -> _state.update { it.copy(loading = false, error = null, memories = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = describe(e)) } }
        }
    }

    /** Opens [name] with its body. */
    fun show(name: String) {
        val c = client ?: return
        _state.update { it.copy(pane = MemoryPane.Detail(name), current = null, actionError = null) }
        val gen = epoch
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.memory(name) } }
            if (gen != epoch) return@launch
            result.onSuccess { m -> _state.update { if (it.pane == MemoryPane.Detail(name)) it.copy(current = m) else it } }
                .onFailure { e ->
                    _state.update { it.copy(actionError = describe(e)) }
                    // Gone elsewhere: the list is stale.
                    if (e is ClaudeApiException && e.httpStatus == 404) reload()
                }
        }
    }

    /** The form for the open memory ([name] set) or a new one (null). */
    fun edit(name: String?) = _state.update { it.copy(pane = MemoryPane.Form(name), actionError = null) }

    /** Saves the form: a new memory is added (409 when the name is taken), an existing one replaced. */
    fun save(draft: MemoryDraft, isNew: Boolean) {
        val c = client ?: return
        MemoryRules.error(draft)?.let { msg -> _state.update { it.copy(actionError = msg) }; return }
        _state.update { it.copy(busy = true, actionError = null) }
        val gen = epoch
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { if (isNew) c.addMemory(draft) else c.replaceMemory(draft) }
            }
            if (gen != epoch) return@launch
            result.onSuccess { m ->
                _state.update {
                    it.copy(busy = false, pane = MemoryPane.Detail(m.name), current = m,
                        memories = (it.memories.filter { x -> x.name != m.name } + m.copy(body = null)).sortedBy { x -> x.name })
                }
            }.onFailure { e ->
                _state.update { it.copy(busy = false, actionError = describe(e)) }
                if (e is ClaudeApiException && e.httpStatus == 404) reload()
            }
        }
    }

    fun delete(name: String) {
        val c = client ?: return
        _state.update { it.copy(busy = true, actionError = null) }
        val gen = epoch
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.deleteMemory(name) } }
            if (gen != epoch) return@launch
            result.onSuccess {
                _state.update {
                    it.copy(busy = false, pane = MemoryPane.Browse, current = null, memories = it.memories.filter { m -> m.name != name })
                }
            }.onFailure { e ->
                _state.update { it.copy(busy = false, actionError = describe(e)) }
                if (e is ClaudeApiException && e.httpStatus == 404) reload()
            }
        }
    }

    /** Quick capture: saves [text] as a new memory named from it. [subject] is a share's title. */
    fun capture(client: ClaudeHostClient, text: String, subject: String? = null) {
        if (_state.value.capture == CaptureStatus.Saving) return
        val seq = ++captureSeq
        _state.update { it.copy(capture = CaptureStatus.Saving) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { client.remember(text, subject) } }
            val current = seq == captureSeq
            result.onSuccess { m ->
                // Saved on the PC even when the dialog was cancelled meanwhile, so the list still gets it.
                _state.update { s ->
                    s.copy(capture = if (current) CaptureStatus.Saved(m.name) else s.capture,
                        memories = if (this@MemoryViewModel.client?.baseUrl == client.baseUrl) {
                            (s.memories.filter { x -> x.name != m.name } + m.copy(body = null)).sortedBy { x -> x.name }
                        } else s.memories)
                }
            }.onFailure { e -> if (current) _state.update { it.copy(capture = CaptureStatus.Failed(describe(e))) } }
        }
    }

    /**
     * Closes quick capture, also while it saves: that save's reply then no longer touches [MemoryUiState.capture] (the
     * request isn't cancelled, as the PC may have saved it already; the list still picks the memory up).
     */
    fun clearCapture() {
        captureSeq++
        _state.update { it.copy(capture = CaptureStatus.Idle) }
    }

    /** The sentence the screen shows; what caused it also goes to the app's log. */
    private fun describe(e: Throwable): String = describeText(e).also { AppLog.shown("claude-memory", it, e) }

    private fun describeText(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            e is ClaudeApiException -> MemoryErrors.describe(e)
            e is IllegalArgumentException -> e.message ?: "Nothing to remember."
            causes.any { it is UnknownHostException || it is ConnectException } ->
                "Can't reach the PC. Is Tailscale on (here and on the PC), and is the agent running?"
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
