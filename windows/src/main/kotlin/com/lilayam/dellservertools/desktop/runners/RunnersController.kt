package com.lilayam.dellservertools.desktop.runners

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.core.proxmox.RunnerAction
import com.lilayam.dellservertools.core.proxmox.RunnersApiException
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.core.proxmox.RunnersSettings
import com.lilayam.dellservertools.core.proxmox.RunnersStatus
import com.lilayam.dellservertools.core.proxmox.UntrustedCertificateException
import com.lilayam.dellservertools.desktop.FingerprintPrompt
import com.lilayam.dellservertools.desktop.ProxmoxController
import com.lilayam.dellservertools.desktop.storage.TrustStore
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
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
    val addingTarget: Boolean = false,
    /** The Proxmox certificate isn't pinned yet (or changed): asking to trust it. */
    val certPrompt: FingerprintPrompt? = null,
) {
    val anyRunning: Boolean get() = actions.any { it.last?.running == true }
    val dirty: Boolean get() = edits.isNotEmpty() || newPool.isNotBlank()
}

/**
 * The pve-runners service on a Proxmox host: status, settings and actions (a port of the Android `RunnersViewModel`).
 * It logs in to Proxmox itself with the profile's credentials and the pinned Proxmox certificate, which the service
 * shares.
 */
class RunnersController(
    private val scope: CoroutineScope,
    private val trust: TrustStore,
    /** Opens a link (adding an org or account) in the browser. */
    private val openUrl: (String) -> Boolean,
    private val restartWaitMs: Long = 4_000,
    private val clientFactory: (ServerProfile, ProxmoxCredentials, String?) -> ProxmoxClient = { p, c, pin ->
        ProxmoxClient(p.host, p.port, c, pin)
    },
) {
    private val _state = MutableStateFlow(RunnersUiState())
    val state: StateFlow<RunnersUiState> = _state.asStateFlow()

    @Volatile
    private var client: RunnersClient? = null
    private var autoRefresh: Job? = null

    /** A GitHub runner manager on a PC: requests are signed with its paired secret, no Proxmox login. */
    fun connect(signed: RunnersClient) {
        _state.value = RunnersUiState(loading = true)
        client = signed
        reload()
    }

    fun connect(profile: ServerProfile, secret: String) {
        _state.value = RunnersUiState(loading = true)
        val credentials = if (profile.usesApiToken) ProxmoxCredentials.ApiToken(profile.apiTokenId.trim(), secret)
        else ProxmoxCredentials.Password(profile.proxmoxUser, secret)
        scope.launch(Dispatchers.IO) {
            val pve = clientFactory(profile, credentials, trust.fingerprintFor(ProxmoxController.tlsId(profile)))
            runCatching { pve.login() }
                .onSuccess {
                    client = RunnersClient(pve, profile.host, profile.runnersPort)
                    reload()
                }
                .onFailure { e ->
                    val cert = pve.rejectedCertificate
                    val tls = cert != null && generateSequence(e) { it.cause }.any { it is SSLException || it is UntrustedCertificateException }
                    _state.update {
                        if (tls && cert != null) it.copy(loading = false, certPrompt = FingerprintPrompt(cert.fingerprint, cert.changed))
                        else it.copy(loading = false, error = "Proxmox login failed: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
        }
    }

    fun trustCertificate(profile: ServerProfile, secret: String) {
        val prompt = _state.value.certPrompt ?: return
        trust.save(ProxmoxController.tlsId(profile), prompt.fingerprint)
        connect(profile, secret)
    }

    fun rejectCertificate() = _state.update { it.copy(certPrompt = null, error = "Certificate not trusted.") }

    /** Follows running actions closely (every 2 s), otherwise keeps the overview fresh (every 10 s). */
    fun startAutoRefresh(fastMs: Long = 2_000, slowMs: Long = 10_000) {
        autoRefresh?.cancel()
        autoRefresh = scope.launch {
            while (isActive) {
                delay(if (_state.value.anyRunning) fastMs else slowMs)
                if (_state.value.settings != null) poll()
            }
        }
    }

    /** Loads everything; unsaved edits are kept unless [discardEdits]. */
    fun reload(discardEdits: Boolean = false) {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val settings = c.settings()
                val actions = c.actions()
                Triple(settings, actions, runCatching { c.status() })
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

    /** Refreshes the status and the running actions' output. */
    fun poll() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            val status = runCatching { c.status() }
            val actions = runCatching { c.actions() }
            if (c !== client) return@launch
            _state.update {
                it.copy(status = status.getOrNull() ?: it.status, statusError = status.exceptionOrNull()?.let(::describe),
                    actions = actions.getOrNull() ?: it.actions)
            }
        }
    }

    fun edit(name: String, value: String) = _state.update { s ->
        val shown = s.settings?.allFields?.firstOrNull { it.name == name }
        val edits = when {
            name.endsWith("_clear") && value == "false" -> s.edits - name
            shown != null && shown.kind != "secret" && shown.value == value -> s.edits - name
            else -> s.edits + (name to value)
        }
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
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.saveSettings(values) }
            if (c !== client) return@launch
            result.onSuccess {
                _state.update { it.copy(saving = false, message = "Saved. pve-runners is restarting.") }
                // The service comes back within seconds; read what it now has.
                delay(restartWaitMs)
                reload(discardEdits = true)
            }.onFailure { e ->
                val msg = if (e is RunnersApiException && e.httpStatus == 422) e.message else describe(e)
                _state.update { it.copy(saving = false, saveError = msg) }
            }
        }
    }

    fun runAction(name: String, args: Map<String, String>) {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.runAction(name, args) }
            if (c !== client) return@launch
            result.onSuccess { started -> _state.update { s -> s.copy(actions = s.actions.map { if (it.name == name) started else it }) } }
                .onFailure { e -> _state.update { it.copy(message = "Couldn't start: ${describe(e)}") } }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    /** Asks the service for a link that adds [name] through GitHub, and opens it in the browser. */
    fun addTarget(name: String, org: Boolean) {
        val c = client ?: return
        _state.update { it.copy(addingTarget = true) }
        scope.launch(Dispatchers.IO) {
            val result = runCatching { c.addTargetLink(name, org) }
            if (c !== client) return@launch
            result.onSuccess { url ->
                val opened = openUrl(url)
                _state.update {
                    it.copy(addingTarget = false, message = if (opened) "Finish on GitHub, then refresh here." else "Couldn't open a browser for $url")
                }
            }.onFailure { e ->
                val msg = when {
                    e is RunnersApiException && e.httpStatus == 422 -> e.message
                    // Services from before the browser page went away have no such call.
                    e is RunnersApiException && e.httpStatus in setOf(404, 405) ->
                        "This pve-runners is too old to add orgs from the app; update it from the Actions tab."
                    else -> describe(e)
                }
                _state.update { it.copy(addingTarget = false, message = "Couldn't add: $msg") }
            }
        }
    }

    private fun describe(e: Throwable): String = describeText(e).also { com.lilayam.dellservertools.core.logs.AppLog.shown("runners", it, e) }

    private fun describeText(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            // The GitHub runner manager on a PC: its pairing codes (linux-agent/API.md).
            e is RunnersApiException && e.code in setOf("unknown_device", "bad_signature", "unsigned") ->
                "This PC doesn't know this computer any more. Edit it and pair again (gh-runner-manager pair)."
            e is RunnersApiException && e.code == "not_owner" ->
                "The PC refused this computer's Tailscale account. Sign in to Tailscale as the PC's owner."
            e is RunnersApiException && e.code == "skew" ->
                "This computer's clock is more than a minute off the PC's; set both to automatic time."
            e is RunnersApiException && e.httpStatus == 401 ->
                "pve-runners refused the login: the account or API token needs Sys.Modify on this node."
            causes.any { it is ConnectException } ->
                "pve-runners isn't answering. Is it installed and running, and is its port right in the server settings?"
            causes.any { it is SocketTimeoutException } -> "pve-runners timed out."
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
