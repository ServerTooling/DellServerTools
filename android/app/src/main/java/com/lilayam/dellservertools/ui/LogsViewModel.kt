package com.lilayam.dellservertools.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lilayam.dellservertools.BuildConfig
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.AgentLogs
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.logs.LogShipWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One Linux PC's log shipping as the Logs screen shows it. [ok] null: unknown or off. */
data class PcLogs(val profileId: String, val name: String, val status: String, val ok: Boolean?)

data class LogsUiState(
    val url: String = "",
    val user: String = "",
    val tokenSet: Boolean = false,
    val configured: Boolean = false,
    /** Lines on the phone not yet sent. */
    val waiting: Int = 0,
    /** Epoch millis of the last accepted send, or 0. */
    val lastOk: Long = 0,
    val lastError: String? = null,
    val pcs: List<PcLogs> = emptyList(),
    val busy: Boolean = false,
    /** What's wrong with the form, shown under it. */
    val formError: String? = null,
    val message: String? = null,
)

/**
 * The Logs screen: where the app's own log goes (Grafana Loki), and the same settings handed to every paired Linux PC's
 * agent (agent feature `logs`), so Loki is set up once, from the phone.
 */
class LogsViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(LogsUiState())
    val state: StateFlow<LogsUiState> = _state.asStateFlow()

    private val store = LokiStore(app)
    private val profiles = ProfileStore(app)
    private val secrets = SecretStore(app)

    /** Tests may swap how a PC is reached. */
    var client: (ServerProfile, String) -> ClaudeHostClient = { p, secret ->
        ClaudeHostClient(p.host, p.port, p.deviceName, secret, appVersion = BuildConfig.VERSION_NAME)
    }

    init {
        reload()
        refreshPcs()
    }

    private fun reload() {
        val s = store.load()
        _state.update {
            it.copy(url = s.url, user = s.user, tokenSet = s.token.isNotBlank(), configured = s.configured,
                waiting = (AppLog.spool ?: LogShipWorker.spool(getApplication())).size(),
                lastOk = store.lastOk, lastError = store.lastError)
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    /** Saves the form ([token] blank keeps the saved one), sends right away, and passes it on to the PCs. */
    fun save(url: String, user: String, token: String) {
        val keep = token.isBlank() && _state.value.tokenSet
        val tokenToUse = if (keep) store.load().token else token
        LokiSettings.problem(url, user, tokenToUse)?.let { p -> _state.update { it.copy(formError = p) }; return }
        val s = LokiSettings.normalized(url, user, tokenToUse)
        store.save(s)
        LogShipWorker.schedule(getApplication())
        AppLog.always("logs", "Logs to Grafana Loki turned on")
        _state.update { it.copy(formError = null) }
        reload()
        sendNow(alsoPcs = true)
    }

    fun turnOff() {
        store.save(null)
        LogShipWorker.cancel(getApplication())
        reload()
        _state.update { it.copy(message = "The app no longer sends logs.") }
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val pcs = withContext(Dispatchers.IO) { forEachPc { c -> c.setLogs(null) } }
            _state.update { it.copy(busy = false, pcs = pcs) }
        }
    }

    /** Sends what's waiting now; with [alsoPcs], hands the settings to every paired Linux PC too. */
    fun sendNow(alsoPcs: Boolean = false) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            // One trip off the main thread: the phone's own send, then the PCs.
            val (r, pcs) = withContext(Dispatchers.IO) {
                val r = LogShipWorker.ship(getApplication())
                val settings = store.load()
                r to if (alsoPcs && settings.configured) forEachPc { c -> c.setLogs(settings) } else null
            }
            reload()
            _state.update {
                it.copy(busy = false, pcs = pcs ?: it.pcs,
                    message = r.error ?: if (r.sent > 0) "Sent ${r.sent} lines." else "Nothing waiting to send.")
            }
        }
    }

    /** Asks every paired Linux PC how its shipping is doing. */
    fun refreshPcs() {
        viewModelScope.launch {
            val pcs = withContext(Dispatchers.IO) { forEachPc { c -> c.logs() } }
            _state.update { it.copy(pcs = pcs) }
        }
    }

    private suspend fun forEachPc(call: (ClaudeHostClient) -> AgentLogs): List<PcLogs> = kotlinx.coroutines.coroutineScope {
        profiles.load().filter { it.type == ServerType.LINUX_CLAUDE && it.deviceName.isNotBlank() }.map { p ->
            async {
                val secret = secrets.load(p.id, SecretKind.CLAUDE_DEVICE)
                    ?: return@async PcLogs(p.id, p.displayName, "Not paired", false)
                runCatching {
                    val c = client(p, secret)
                    if (!c.info().hasLogs) return@async PcLogs(p.id, p.displayName, "Its agent is too old to send logs; update it", false)
                    describe(call(c))
                }.getOrElse { e ->
                    AppLog.warn("logs", "Couldn't reach ${p.displayName} for its log settings", e)
                    val what = (e as? ClaudeApiException)?.userMessage() ?: "Couldn't reach the PC"
                    PcLogs(p.id, p.displayName, what, false)
                }.copy(profileId = p.id, name = p.displayName)
            }
        }.awaitAll()
    }

    private fun describe(l: AgentLogs): PcLogs = when {
        !l.configured -> PcLogs("", "", "Not sending logs", null)
        l.lastError != null -> PcLogs("", "", l.lastError, false)
        l.lastPushEpochSeconds != null -> PcLogs("", "", "Sending · last ${LogsTime.format(l.lastPushEpochSeconds * 1000)}", true)
        else -> PcLogs("", "", "Set up; nothing sent yet", true)
    }
}

object LogsTime {
    fun format(millis: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String =
        java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(zone).format(java.time.Instant.ofEpochMilli(millis))
}
