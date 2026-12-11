package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.logs.AppLog
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lilayam.dellservertools.core.proxmox.RunnerAction
import com.lilayam.dellservertools.core.proxmox.RunnersApiException
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.core.proxmox.RunnersSettings
import com.lilayam.dellservertools.core.proxmox.RunnersStatus
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RunnersUiState(
    val loading: Boolean = false,
    val error: String? = null,
    val status: RunnersStatus? = null,
    val statusError: String? = null,
    val settings: RunnersSettings? = null,
    val actions: List<RunnerAction> = emptyList(),
    /** Settings changed in the form but not saved, by field name. */
    val edits: Map<String, String> = emptyMap(),
    val newPool: String = "",
    val saving: Boolean = false,
    /** Why the last save was refused (the service's validation message). */
    val saveError: String? = null,
    val message: String? = null,
    /** A link to open in the browser once, to add an org or account. */
    val openUrl: String? = null,
    val addingTarget: Boolean = false,
) {
    val anyRunning: Boolean get() = actions.any { it.last?.running == true }
    val dirty: Boolean get() = edits.isNotEmpty() || newPool.isNotBlank()
}

/** The pve-runners service on a Proxmox host: status, settings and actions, as its page had them. */
class RunnersViewModel : ViewModel() {
    private val _state = MutableStateFlow(RunnersUiState())
    val state: StateFlow<RunnersUiState> = _state.asStateFlow()

    private var client: RunnersClient? = null

    fun open(client: RunnersClient) {
        if (this.client?.baseUrl == client.baseUrl && _state.value.settings != null) {
            this.client = client
            return
        }
        this.client = client
        _state.value = RunnersUiState(loading = true)
        reload()
    }

    /** Loads everything; unsaved edits are kept unless [discardEdits]. */
    fun reload(discardEdits: Boolean = false) {
        val c = client ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val settings = c.settings()
                    val actions = c.actions()
                    val status = runCatching { c.status() }
                    Triple(settings, actions, status)
                }
            }
            if (c !== client) return@launch
            result.onSuccess { (settings, actions, status) ->
                _state.update {
                    it.copy(loading = false, error = null, settings = settings, actions = actions,
                        status = status.getOrNull() ?: it.status, statusError = status.exceptionOrNull()?.let(::describe),
                        edits = if (discardEdits) emptyMap() else it.edits, newPool = if (discardEdits) "" else it.newPool)
                }
            }.onFailure { e -> _state.update { it.copy(loading = false, error = describe(e)) } }
        }
    }

    /** Refreshes the status and the running actions' output, for the auto-refresh. */
    fun poll() {
        val c = client ?: return
        viewModelScope.launch {
            val status = withContext(Dispatchers.IO) { runCatching { c.status() } }
            val actions = withContext(Dispatchers.IO) { runCatching { c.actions() } }
            if (c !== client) return@launch
            _state.update {
                it.copy(status = status.getOrNull() ?: it.status, statusError = status.exceptionOrNull()?.let(::describe),
                    actions = actions.getOrNull() ?: it.actions)
            }
        }
    }

    fun edit(name: String, value: String) = _state.update { s ->
        val shown = s.settings?.allFields?.firstOrNull { it.name == name }
        val edits = if (name.endsWith("_clear") && value == "false") s.edits - name else if (shown != null && shown.kind != "secret" && shown.value == value) s.edits - name else s.edits + (name to value)
        s.copy(edits = edits, saveError = null)
    }

    fun setNewPool(name: String) = _state.update { it.copy(newPool = name, saveError = null) }

    fun discardEdits() = _state.update { it.copy(edits = emptyMap(), newPool = "", saveError = null) }

    /** Saves every setting; the service validates the whole config and restarts with it. */
    fun save() {
        val c = client ?: return
        val s = _state.value
        val settings = s.settings ?: return
        val values = settings.saveValues(s.edits, s.newPool)
        _state.update { it.copy(saving = true, saveError = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.saveSettings(values) } }
            if (c !== client) return@launch
            result.onSuccess {
                _state.update { it.copy(saving = false, message = "Saved. The service is restarting.") }
                // The service comes back within seconds; read what it now has.
                delay(RESTART_WAIT_MS)
                reload(discardEdits = true)
            }.onFailure { e ->
                val msg = if (e is RunnersApiException && e.httpStatus == 422) e.message else describe(e)
                _state.update { it.copy(saving = false, saveError = msg) }
            }
        }
    }

    fun runAction(name: String, args: Map<String, String>) {
        val c = client ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.runAction(name, args) } }
            if (c !== client) return@launch
            result.onSuccess { started ->
                _state.update { s -> s.copy(actions = s.actions.map { if (it.name == name) started else it }) }
            }.onFailure { e -> _state.update { it.copy(message = "Couldn't start: ${describe(e)}") } }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    /** Asks the service for a link that adds [name] through GitHub in the browser. */
    fun addTarget(name: String, org: Boolean) {
        val c = client ?: return
        _state.update { it.copy(addingTarget = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { c.addTargetLink(name, org) } }
            if (c !== client) return@launch
            _state.update { s ->
                result.fold(
                    onSuccess = { s.copy(addingTarget = false, openUrl = it, message = "Finish on GitHub, then refresh here.") },
                    onFailure = { e ->
                        val msg = when {
                            e is RunnersApiException && e.httpStatus == 422 -> e.message
                            // Services from before the browser page went away have no such call.
                            e is RunnersApiException && e.httpStatus in setOf(404, 405) ->
                                "This pve-runners is too old to add orgs from the app; update it from the Actions tab."
                            else -> describe(e)
                        }
                        s.copy(addingTarget = false, message = "Couldn't add: $msg")
                    },
                )
            }
        }
    }

    fun urlOpened() = _state.update { it.copy(openUrl = null) }

    /** The sentence the screen shows; what caused it also goes to the app's log. */
    private fun describe(e: Throwable): String = describeText(e).also { AppLog.shown("runners", it, e) }

    private fun describeText(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            // The GitHub runner manager on a PC: its pairing codes (linux-agent/API.md).
            e is RunnersApiException && e.code in setOf("unknown_device", "bad_signature", "unsigned") ->
                "This PC doesn't know this phone any more. Edit it and pair again (gh-runner-manager pair)."
            e is RunnersApiException && e.code == "not_owner" ->
                "The PC refused this phone's Tailscale account. Sign in to Tailscale as the PC's owner."
            e is RunnersApiException && e.code == "skew" ->
                "This phone's clock is more than a minute off the PC's; set both to automatic time."
            e is RunnersApiException && e.httpStatus == 401 ->
                "pve-runners refused the login: the account or API token needs Sys.Modify on this node."
            causes.any { it is ConnectException } ->
                "pve-runners isn't answering. Is it installed and running, and is its port right in the server settings?"
            causes.any { it is SocketTimeoutException } -> "pve-runners timed out."
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    private companion object {
        const val RESTART_WAIT_MS = 4_000L
    }
}
