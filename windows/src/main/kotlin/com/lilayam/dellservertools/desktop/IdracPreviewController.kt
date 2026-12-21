package com.lilayam.dellservertools.desktop

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.idrac.IdracWebClient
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

data class IdracPreviewState(
    val loading: Boolean = false,
    val image: ByteArray? = null,
    val error: String? = null,
    val certPrompt: FingerprintPrompt? = null,
)

/** How often the iDRAC preview refreshes itself while "Auto" is on (Android's interval). */
const val PREVIEW_AUTO_REFRESH_MS = 3_000L

/** The iDRAC "Virtual Console Preview": logs in, grabs the screen image, logs out again (sessions are scarce). */
class IdracPreviewController(
    private val scope: CoroutineScope,
    private val trust: TrustStore,
    private val clientFactory: (ServerProfile, String, String?) -> IdracWebClient = { p, pw, pin ->
        IdracWebClient(p.host, p.webPort, p.username, pw, pin)
    },
) {
    private val _state = MutableStateFlow(IdracPreviewState())
    val state: StateFlow<IdracPreviewState> = _state.asStateFlow()

    fun refresh(profile: ServerProfile, password: String) {
        if (_state.value.loading) return
        _state.update { it.copy(loading = true, error = null, certPrompt = null) }
        scope.launch(Dispatchers.IO) {
            val client = clientFactory(profile, password, trust.fingerprintFor(tlsId(profile)))
            try {
                val png = client.captureScreen()
                _state.update { it.copy(loading = false, image = png) }
            } catch (e: Exception) {
                val cert = client.rejectedCertificate
                val tlsFailure = cert != null && generateSequence<Throwable>(e) { it.cause }
                    .any { it is SSLException || it is UntrustedCertificateException }
                _state.update {
                    if (tlsFailure && cert != null) {
                        it.copy(loading = false, certPrompt = FingerprintPrompt(cert.fingerprint, cert.changed))
                    } else {
                        it.copy(loading = false, error = e.message ?: e.javaClass.simpleName)
                    }
                }
            } finally {
                runCatching { client.logout() }
            }
        }
    }

    private var auto: kotlinx.coroutines.Job? = null

    /**
     * Android's "Auto": refresh every [intervalMs] until [stopAuto], never while a certificate question is open (a
     * refresh would close it). Runs on the controller's scope, not the composition's, so UI tests can go idle.
     */
    fun startAuto(profile: ServerProfile, password: String, intervalMs: Long = PREVIEW_AUTO_REFRESH_MS) {
        auto?.cancel()
        auto = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(intervalMs)
                if (_state.value.certPrompt == null) refresh(profile, password)
            }
        }
    }

    fun stopAuto() {
        auto?.cancel()
        auto = null
    }

    /** The user approved the certificate shown in [IdracPreviewState.certPrompt]; pin it and retry. */
    fun trustCertificate(profile: ServerProfile, password: String) {
        val prompt = _state.value.certPrompt ?: return
        trust.save(tlsId(profile), prompt.fingerprint)
        _state.update { it.copy(certPrompt = null) }
        refresh(profile, password)
    }

    fun rejectCertificate() = _state.update { it.copy(certPrompt = null, error = "Certificate not trusted.") }

    companion object {
        fun tlsId(profile: ServerProfile) = TrustStore.tlsId(profile.host, profile.webPort)
    }
}
