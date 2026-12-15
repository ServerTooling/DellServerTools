package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.AlertMemory
import com.lilayam.dellservertools.core.claude.AlertRef
import com.lilayam.dellservertools.core.claude.AlertRouting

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
    /** The one session it is about (a batch of several has none): a click without a link opens it, see [AlertRouting]. */
    val ref: AlertRef? = null,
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

    private val _openRequest = MutableStateFlow<OpenRequest?>(null)

    /**
     * A Linux PC's Control Deck the app should show (a click on an alert without a link), and the session to open
     * there if the alert was about one; see [consumeOpen].
     */
    val openRequest: StateFlow<OpenRequest?> = _openRequest.asStateFlow()

    data class OpenRequest(val profileId: String, val ref: AlertRef? = null)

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
        var asked = 0
        var failed = 0
        hosts().forEach { (profile, client) ->
            asked++
            runCatching {
                val info = client.info()
                if (!info.hasSessionState) return@runCatching
                val sessions = client.sessionsState()
                val folders = if (sessions.any { it.needsYou }) runCatching { client.folders().folders }.getOrDefault(emptyList())
                else emptyList()
                process(profile, info.hostname.ifBlank { profile.displayName }, sessions) { SessionAlerts.link(it, folders) }
            }.onFailure { failed++; com.lilayam.dellservertools.core.logs.AppLog.warn("needs-you", "Couldn't ask ${profile.displayName}", it) }
        }
        // What the background check did, as Android's NeedsYouWorker logs it (repeats are dropped by AppLog).
        if (asked > 0) com.lilayam.dellservertools.core.logs.AppLog.info("needs-you", "Background check: $asked asked, $failed unreachable")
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
            show(DesktopAlert(DesktopAlert.Kind.NEEDS_YOU, SessionAlerts.title(s), SessionAlerts.text(s, host), profile.id, link(s),
                AlertRef(s.sessionId, s.folder, s.run)))
        }
        batch = batch.prune(nowSeconds())
        if (d.finished.isNotEmpty()) {
            batch = batch.add(d.finished.map { FinishedItem(profile.id, host, it.sessionId, it.name, nowSeconds(), it.folder, it.run) })
            show(DesktopAlert(DesktopAlert.Kind.FINISHED, batch.title, batch.text, profile.id, ref = batch.single?.ref))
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
        _openRequest.value = OpenRequest(a.profileId, a.ref)
        return false
    }

    /** [sessionId] of [profileId] was opened straight from its alert: it is read, the rest of the batch stays. */
    @Synchronized
    fun opened(profileId: String, sessionId: String) {
        batch = batch.without(profileId, sessionId)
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
