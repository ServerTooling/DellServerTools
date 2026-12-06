package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.proxmox.ClusterResource
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.core.proxmox.UntrustedCertificateException
import com.lilayam.dellservertools.desktop.storage.TrustStore
import javax.net.ssl.SSLException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ProxmoxUiState(
    val loading: Boolean = false,
    val version: String? = null,
    val resources: List<ClusterResource> = emptyList(),
    val error: String? = null,
    val certPrompt: FingerprintPrompt? = null,
    /** Last action's outcome, e.g. "Started vm 100 (task UPID...)". */
    val message: String? = null,
) {
    val nodes get() = resources.filter { it.type == "node" }
    val guests get() = resources.filter { it.guestType != null && !it.template }.sortedBy { it.vmid }
}

/** Proxmox VE connection of one profile: login (password or API token), the resource list and power actions. */
class ProxmoxController(
    private val scope: CoroutineScope,
    private val trust: TrustStore,
    private val clientFactory: (ServerProfile, ProxmoxCredentials, String?) -> ProxmoxClient = { p, c, pin ->
        ProxmoxClient(p.host, p.port, c, pin)
    },
) {
    private val _state = MutableStateFlow(ProxmoxUiState())
    val state: StateFlow<ProxmoxUiState> = _state.asStateFlow()

    private var client: ProxmoxClient? = null
    private var lastProfile: ServerProfile? = null
    private var lastSecret: String? = null

    /**
     * Certificates the app itself just installed (uploaded, or Proxmox's own after removing a custom one). The next
     * handshake that presents one is trusted without asking, since it came over the already pinned connection.
     */
    private val expectedCertificates = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun expectCertificate(fingerprint: String) {
        if (fingerprint.isNotBlank()) expectedCertificates += fingerprint.uppercase()
    }

    /** After pveproxy restarted with another certificate: reconnect once it is back, trusting [fingerprint] if it shows. */
    fun reconnectWithCertificate(fingerprint: String?, waitMs: Long = RESTART_WAIT_MS) {
        fingerprint?.let(::expectCertificate)
        scope.launch {
            kotlinx.coroutines.delay(waitMs)
            val p = lastProfile ?: return@launch
            connect(p, lastSecret ?: return@launch)
        }
    }

    /** The logged-in client, for the node tools (desktop/node/) and guest screens (desktop/guests/) that make their own calls. */
    val connectedClient: ProxmoxClient? get() = client

    fun connect(profile: ServerProfile, secret: String) {
        lastProfile = profile
        lastSecret = secret
        _state.update { it.copy(loading = true, error = null, certPrompt = null) }
        val credentials = if (profile.usesApiToken) {
            ProxmoxCredentials.ApiToken(profile.apiTokenId, secret)
        } else {
            ProxmoxCredentials.Password(profile.proxmoxUser, secret)
        }
        scope.launch(Dispatchers.IO) {
            val c = clientFactory(profile, credentials, trust.fingerprintFor(tlsId(profile)))
            runCatching {
                c.login()
                client = c
                c.version() to c.resources()
            }.onSuccess { (version, resources) ->
                _state.update { it.copy(loading = false, version = version, resources = resources) }
            }.onFailure { e -> fail(c, e) }
        }
    }

    fun refresh() {
        val c = client ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { c.resources() }
                .onSuccess { r -> _state.update { it.copy(resources = r) } }
                .onFailure { e -> fail(c, e) }
        }
    }

    /** start, stop, shutdown or reboot a VM or container. */
    fun guestAction(guest: ClusterResource, action: String) {
        val c = client ?: return
        val type = guest.guestType ?: return
        val vmid = guest.vmid ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { c.guestAction(guest.node, type, vmid, action) }
                .onSuccess { upid ->
                    _state.update { it.copy(message = "${action.replaceFirstChar(Char::uppercase)} ${type.label} $vmid (task ${upid ?: "-"})") }
                    refresh()
                }
                .onFailure { e -> _state.update { it.copy(message = "$action failed: ${e.message}") } }
        }
    }

    fun trustCertificate(profile: ServerProfile, secret: String) {
        val prompt = _state.value.certPrompt ?: return
        trust.save(tlsId(profile), prompt.fingerprint)
        connect(profile, secret)
    }

    fun rejectCertificate() = _state.update { it.copy(certPrompt = null, error = "Certificate not trusted.") }

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun fail(c: ProxmoxClient, e: Throwable) {
        val cert = c.rejectedCertificate
        val p = lastProfile
        val secret = lastSecret
        if (cert != null && p != null && secret != null && expectedCertificates.remove(cert.fingerprint.uppercase()) &&
            generateSequence<Throwable>(e) { it.cause }.any { it is SSLException || it is UntrustedCertificateException }
        ) {
            trust.save(tlsId(p), cert.fingerprint)
            connect(p, secret)
            return
        }
        val tlsFailure = cert != null && generateSequence<Throwable>(e) { it.cause }
            .any { it is SSLException || it is UntrustedCertificateException }
        _state.update {
            if (tlsFailure && cert != null) {
                it.copy(loading = false, certPrompt = FingerprintPrompt(cert.fingerprint, cert.changed))
            } else {
                it.copy(loading = false, error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    companion object {
        const val RESTART_WAIT_MS = 3_000L

        fun tlsId(profile: ServerProfile) = TrustStore.tlsId(profile.host, profile.port)
    }
}
