package com.lilayam.dellservertools.ui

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

    fun open(client: ClaudeHostClient) {
        if (this.client?.baseUrl == client.baseUrl) {
            this.client = client
            if (_state.value.error == null && _state.value.memories.isNotEmpty()) return
        } else {
            this.client = client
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
        _state.update { it.copy(loading = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.memories() } }
            if (c !== client) return@launch
            result.onSuccess { list -> _state.update { it.copy(loading = false, error = null, memories = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = describe(e)) } }
        }
    }

    /** Opens [name] with its body. */
    fun show(name: String) {
        val c = client ?: return
        _state.update { it.copy(pane = MemoryPane.Detail(name), current = null, actionError = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.memory(name) } }
            if (c !== client) return@launch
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
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { if (isNew) c.addMemory(draft) else c.replaceMemory(draft) }
            }
            if (c !== client) return@launch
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
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.deleteMemory(name) } }
            if (c !== client) return@launch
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
        _state.update { it.copy(capture = CaptureStatus.Saving) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { client.remember(text, subject) } }
            result.onSuccess { m ->
                _state.update { s ->
                    s.copy(capture = CaptureStatus.Saved(m.name),
                        memories = if (this@MemoryViewModel.client?.baseUrl == client.baseUrl) {
                            (s.memories.filter { x -> x.name != m.name } + m.copy(body = null)).sortedBy { x -> x.name }
                        } else s.memories)
                }
            }.onFailure { e -> _state.update { it.copy(capture = CaptureStatus.Failed(describe(e))) } }
        }
    }

    fun clearCapture() = _state.update { it.copy(capture = CaptureStatus.Idle) }

    private fun describe(e: Throwable): String {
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
