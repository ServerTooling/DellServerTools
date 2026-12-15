package com.lilayam.dellservertools.desktop.runners

import com.lilayam.dellservertools.core.JsonFileStore
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.core.proxmox.RunnerAlerts
import com.lilayam.dellservertools.core.proxmox.RunnerFailures
import com.lilayam.dellservertools.core.proxmox.RunnerWatch
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.claude.DesktopAlert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Which Proxmox hosts have pve-runners and what was already alerted for them, kept in a small file. */
class RunnerWatchStore(private val store: JsonFileStore?) {
    private var memoryOnly = RunnerWatch()

    @Synchronized
    // An unreadable file reads as nothing watched: at worst an alert is repeated, so no need to refuse like reminders do.
    fun watch(): RunnerWatch = if (store == null) memoryOnly else RunnerWatch.fromJson(runCatching { store?.read() }.getOrNull())

    @Synchronized
    fun save(w: RunnerWatch) {
        if (store == null) memoryOnly = w else store.write(w.toJson().toString())
    }

    /** The Runners screen read this host's status: the background check may look at it from now on. */
    @Synchronized
    fun startWatching(profileId: String) {
        val w = watch()
        if (!w.watching(profileId)) save(w.watch(profileId))
    }
}

/**
 * The Windows side of the runner-failure alerts: while the app runs, the watched Proxmox hosts (credentials stored in
 * the app) are asked for their runners' status every few minutes, and a tray notification says when a runner or its
 * service newly fails. What counts as a failure, and the once-per-failure memory, are the shared [RunnerAlerts]; an
 * unreachable network is not a failure.
 */
class RunnerFailurePoller(
    private val scope: CoroutineScope,
    private val store: RunnerWatchStore,
    private val hosts: () -> List<Pair<ServerProfile, RunnersClient>>,
    private val notify: (DesktopAlert) -> Unit,
) {
    private var job: Job? = null

    fun start(periodMs: Long = 5 * 60_000, firstDelayMs: Long = 15_000) {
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

    @Synchronized
    fun pollOnce() {
        var asked = 0
        var failed = 0
        hosts().forEach { (profile, client) ->
            asked++
            runCatching {
                val check = RunnerFailures.check(client)
                val w = store.watch()
                val d = RunnerAlerts.decide(w.memory(profile.id), check)
                if (d.memory != w.memory(profile.id)) store.save(w.with(profile.id, d.memory))
                RunnerAlerts.summary(d.notify)?.let { (title, text) ->
                    notify(DesktopAlert(DesktopAlert.Kind.RUNNER_FAILURE, title, text, profile.id))
                }
            }.onFailure { failed++; com.lilayam.dellservertools.core.logs.AppLog.warn("runner-alerts", "Couldn't check ${profile.displayName}", it) }
        }
        if (asked > 0) com.lilayam.dellservertools.core.logs.AppLog.info("runner-alerts", "Background check: $asked asked, $failed unreachable")
    }

    companion object {
        /** Watched Proxmox hosts whose password or API token the app has stored, and paired GitHub runner managers. */
        fun hosts(services: Services, store: RunnerWatchStore): List<Pair<ServerProfile, RunnersClient>> {
            val watched = store.watch()
            val managers = services.profiles.value.filter { watched.watching(it.id) }.mapNotNull { p ->
                com.lilayam.dellservertools.desktop.claude.ClaudeAccess.managerClient(services, p)?.let { p to it }
            }
            return managers + services.profiles.value.filter { it.type == ServerType.PROXMOX && watched.watching(it.id) }.mapNotNull { p ->
                val secret = services.storedSecret(p) ?: return@mapNotNull null
                val creds = if (p.usesApiToken) ProxmoxCredentials.ApiToken(p.apiTokenId.trim(), secret)
                else ProxmoxCredentials.Password(p.proxmoxUser, secret)
                p to RunnersClient(ProxmoxClient(p.host, p.port, creds, services.trust.fingerprintFor(
                    com.lilayam.dellservertools.desktop.ProxmoxController.tlsId(p))), p.host, p.runnersPort)
            }
        }
    }
}
