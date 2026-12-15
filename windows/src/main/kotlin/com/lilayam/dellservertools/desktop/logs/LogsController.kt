package com.lilayam.dellservertools.desktop.logs

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.AgentLogs
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.ClaudeAccess
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One Linux PC's log shipping as the Logs screen shows it. [ok] null: unknown or off. */
data class PcLogs(val profileId: String, val name: String, val status: String, val ok: Boolean?)

data class LogsUiState(
    val url: String = "",
    val user: String = "",
    val tokenSet: Boolean = false,
    val configured: Boolean = false,
    /** Lines on this computer not yet sent. */
    val waiting: Int = 0,
    /** Epoch millis of the last accepted send, or 0. */
    val lastOk: Long = 0,
    val lastError: String? = null,
    val pcs: List<PcLogs> = emptyList(),
    val busy: Boolean = false,
    val formError: String? = null,
    val message: String? = null,
)

/**
 * The Logs screen (Android's LogsViewModel): where this app's own log goes (Grafana Loki), and the same settings handed
 * to every paired Linux PC's agent (agent feature `logs`), so Loki is set up once.
 */
class LogsController(
    private val scope: CoroutineScope,
    private val services: Services,
    private val client: (ServerProfile) -> ClaudeHostClient? = { p -> ClaudeAccess.client(services, p) },
) {
    private val logs = services.logs
    private val store = logs.store
    private val _state = MutableStateFlow(LogsUiState())
    val state: StateFlow<LogsUiState> = _state.asStateFlow()

    init {
        reload()
    }

    private fun reload() {
        val s = store.load()
        _state.update {
            it.copy(url = s.url, user = s.user, tokenSet = s.token.isNotBlank(), configured = s.configured,
                waiting = logs.spool.size(), lastOk = store.lastOk, lastError = store.lastError)
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    /** Saves the form ([token] blank keeps the saved one), sends right away, and passes it on to the PCs. */
    fun save(url: String, user: String, token: String) {
        val keep = token.isBlank() && _state.value.tokenSet
        val tokenToUse = if (keep) store.load().token else token
        LokiSettings.problem(url, user, tokenToUse)?.let { p -> _state.update { it.copy(formError = p) }; return }
        store.save(LokiSettings.normalized(url, user, tokenToUse))
        logs.schedule()
        AppLog.always("logs", "Logs to Grafana Loki turned on")
        _state.update { it.copy(formError = null) }
        reload()
        sendNow(alsoPcs = true)
    }

    fun turnOff() {
        store.save(null)
        logs.cancel()
        reload()
        _state.update { it.copy(message = "This computer no longer sends logs.", busy = true) }
        scope.launch {
            val pcs = forEachPc { c -> c.setLogs(null) }
            _state.update { it.copy(busy = false, pcs = pcs) }
        }
    }

    /** Sends what's waiting now; with [alsoPcs], hands the settings to every paired Linux PC too. */
    fun sendNow(alsoPcs: Boolean = false) {
        _state.update { it.copy(busy = true) }
        scope.launch(Dispatchers.IO) {
            val r = logs.ship()
            val settings = store.load()
            val pcs = if (alsoPcs && settings.configured) forEachPc { c -> c.setLogs(settings) } else null
            reload()
            _state.update {
                it.copy(busy = false, pcs = pcs ?: it.pcs,
                    message = r.error ?: if (r.sent > 0) "Sent ${r.sent} lines." else "Nothing waiting to send.")
            }
        }
    }

    /** Asks every paired Linux PC how its shipping is doing. */
    fun refreshPcs() {
        scope.launch {
            val pcs = forEachPc { c -> c.logs() }
            _state.update { it.copy(pcs = pcs) }
        }
    }

    private suspend fun forEachPc(call: (ClaudeHostClient) -> AgentLogs): List<PcLogs> = coroutineScope {
        services.profiles.value.filter { it.type == ServerType.LINUX_CLAUDE && it.deviceName.isNotBlank() }.map { p ->
            async(Dispatchers.IO) {
                val c = client(p) ?: return@async PcLogs(p.id, p.displayName, "Not paired", false)
                runCatching {
                    if (!c.info().hasLogs) return@async PcLogs(p.id, p.displayName, "Its agent is too old to send logs; update it", false)
                    describe(call(c))
                }.getOrElse { e ->
                    AppLog.warn("logs", "Couldn't reach ${p.displayName} for its log settings", e)
                    PcLogs("", "", (e as? ClaudeApiException)?.userMessage() ?: "Couldn't reach the PC", false)
                }.copy(profileId = p.id, name = p.displayName)
            }
        }.awaitAll()
    }

    private fun describe(l: AgentLogs): PcLogs = when {
        !l.configured -> PcLogs("", "", "Not sending logs", null)
        l.lastError != null -> PcLogs("", "", l.lastError, false)
        l.lastPushEpochSeconds != null -> PcLogs("", "", "Sending - last ${LogsTime.format(l.lastPushEpochSeconds * 1000)}", true)
        else -> PcLogs("", "", "Set up; nothing sent yet", true)
    }
}

object LogsTime {
    fun format(millis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(zone).format(Instant.ofEpochMilli(millis))
}
