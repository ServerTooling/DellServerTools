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

    fun open(client: ClaudeHostClient) {
        this.client = client
        _state.value = MemoryUiState()
        reload()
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
        val c = client ?: return
        _state.update { it.copy(loading = true) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.memories() }
            if (c !== client) return@launch
            result.onSuccess { list -> _state.update { it.copy(loading = false, error = null, memories = list) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = describe(e)) } }
        }
    }

    fun show(name: String) {
        val c = client ?: return
        _state.update { it.copy(pane = MemoryPane.Detail(name), current = null, actionError = null) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.memory(name) }
            if (c !== client) return@launch
            result.onSuccess { m -> _state.update { if (it.pane == MemoryPane.Detail(name)) it.copy(current = m) else it } }
                .onFailure { e ->
                    _state.update { it.copy(actionError = describe(e)) }
                    if (e is ClaudeApiException && e.httpStatus == 404) reload()
                }
        }
    }

    fun edit(name: String?) = _state.update { it.copy(pane = MemoryPane.Form(name), actionError = null) }

    /** Saves the form: a new memory is added (409 when the name is taken), an existing one replaced. */
    fun save(draft: MemoryDraft, isNew: Boolean) {
        val c = client ?: return
        MemoryRules.error(draft)?.let { msg -> _state.update { it.copy(actionError = msg) }; return }
        _state.update { it.copy(busy = true, actionError = null) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { if (isNew) c.addMemory(draft) else c.replaceMemory(draft) }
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
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.deleteMemory(name) }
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

    /** Quick capture: saves [text] as a new memory named from it, on [client]'s PC. */
    fun capture(client: ClaudeHostClient, text: String) {
        if (_state.value.capture == CaptureStatus.Saving) return
        _state.update { it.copy(capture = CaptureStatus.Saving) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { client.remember(text) }
            result.onSuccess { m -> _state.update { it.copy(capture = CaptureStatus.Saved(m.name)) } }
                .onFailure { e -> _state.update { it.copy(capture = CaptureStatus.Failed(describe(e))) } }
        }
    }

    fun clearCapture() = _state.update { it.copy(capture = CaptureStatus.Idle) }

    private fun describe(e: Throwable): String = when (e) {
        is ClaudeApiException -> MemoryErrors.describe(e)
        is IllegalArgumentException -> e.message ?: "Nothing to remember."
        else -> ClaudeErrors.describe(e)
    }
}
