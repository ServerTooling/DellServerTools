package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.AlertMemory
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.FinishedBatch
import com.lilayam.dellservertools.core.claude.FinishedItem
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.desktop.ExternalLinks
import com.lilayam.dellservertools.desktop.Services
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A tray notification to show. */
data class DesktopAlert(
    val kind: Kind,
    val title: String,
    val text: String,
    /** The Linux PC it is about (the newest one, for a batch). */
    val profileId: String,
    /** The Remote Control link a click opens, or null to open the PC's Control Deck. */
    val link: String? = null,
) {
    enum class Kind { NEEDS_YOU, FINISHED, RUNNER_FAILURE, REMINDER }
}

/**
 * The Windows side of the Claude alerts: while the app runs, every paired Linux PC whose agent has `session_state` is
 * asked which sessions need you, and [notify] gets a tray notification per new wait plus one batched "Finished" one.
 * The decisions are the shared [SessionAlerts]; only the memory lives here (in memory: there is no background poll
 * once the app is closed). A click opens the session through its Remote Control link; the app never answers for you.
 */
class NeedsYouPoller(
    private val scope: CoroutineScope,
    private val hosts: () -> List<Pair<ServerProfile, ClaudeHostClient>>,
    private val notify: (DesktopAlert) -> Unit,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val memory = ConcurrentHashMap<String, AlertMemory>()
    private var batch = FinishedBatch()
    private var job: Job? = null

    /** The alert shown last, which a click on the tray icon or its notification opens. */
    @Volatile
    var lastAlert: DesktopAlert? = null
        private set

    private val _openRequest = MutableStateFlow<String?>(null)

    /** A Linux PC whose Control Deck the app should show (a click on an alert without a link); see [consumeOpen]. */
    val openRequest: StateFlow<String?> = _openRequest.asStateFlow()

    fun start(periodMs: Long = 60_000, firstDelayMs: Long = 5_000) {
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            delay(firstDelayMs)
            while (isActive) {
                pollOnce()
                delay(periodMs)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** One round over every paired PC. One PC off or unreachable doesn't keep the others from being asked. */
    fun pollOnce() {
        hosts().forEach { (profile, client) ->
            runCatching {
                val info = client.info()
                if (!info.hasSessionState) return@runCatching
                val sessions = client.sessionsState()
                val folders = if (sessions.any { it.needsYou }) runCatching { client.folders().folders }.getOrDefault(emptyList())
                else emptyList()
                process(profile, info.hostname.ifBlank { profile.displayName }, sessions) { SessionAlerts.link(it, folders) }
            }
        }
    }

    /**
     * The PC's Control Deck had [shown] on screen (see [SessionAlerts.seenOnDeck]): those waits count as seen, and its
     * finished sessions as read. Merged into what the polls recorded: waits it didn't show are still announced.
     */
    @Synchronized
    fun seen(profileId: String, shown: List<LiveSession>) {
        memory[profileId] = (memory[profileId] ?: AlertMemory()).seen(shown)
        batch = batch.without(profileId)
    }

    @Synchronized
    private fun process(profile: ServerProfile, host: String, sessions: List<LiveSession>, link: (LiveSession) -> String?) {
        val d = SessionAlerts.decide(memory[profile.id] ?: AlertMemory(), sessions)
        memory[profile.id] = d.memory
        d.notify.forEach { s ->
            show(DesktopAlert(DesktopAlert.Kind.NEEDS_YOU, SessionAlerts.title(s), SessionAlerts.text(s, host), profile.id, link(s)))
        }
        batch = batch.prune(nowSeconds())
        if (d.finished.isNotEmpty()) {
            batch = batch.add(d.finished.map { FinishedItem(profile.id, host, it.sessionId, it.name, nowSeconds()) })
            show(DesktopAlert(DesktopAlert.Kind.FINISHED, batch.title, batch.text, profile.id))
        }
    }

    private fun show(alert: DesktopAlert) {
        lastAlert = alert
        notify(alert)
    }

    /**
     * A click on the tray: the last alert's Remote Control link (true: opened in the browser), else a request to show
     * its PC's Control Deck ([openRequest]).
     */
    fun openLast(browse: (String) -> Boolean = { ExternalLinks.open(it) }): Boolean {
        val a = lastAlert ?: return false
        if (a.link != null && browse(a.link)) return true
        _openRequest.value = a.profileId
        return false
    }

    fun consumeOpen() {
        _openRequest.value = null
    }

    companion object {
        /** Every paired Linux PC with a signing client. */
        fun pairedHosts(services: Services): List<Pair<ServerProfile, ClaudeHostClient>> =
            services.profiles.value.mapNotNull { p -> ClaudeAccess.client(services, p)?.let { p to it } }
    }
}
