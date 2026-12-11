package com.lilayam.dellservertools.alerts

import com.lilayam.dellservertools.core.logs.AppLog
import android.app.Application
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.ProxmoxCredentials
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.ui.ProfileStore
import com.lilayam.dellservertools.ui.SecretKind
import com.lilayam.dellservertools.ui.SecretStore
import com.lilayam.dellservertools.ui.TrustStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The background check behind the runner-failure alerts, every 15 minutes (WorkManager's shortest period). It asks the
 * watched Proxmox hosts whose credentials are stored on the phone (an API token, or a remembered password), and the
 * paired GitHub runner managers. A host
 * that can't be reached is skipped: an unreachable network is not a runner failure.
 */
class RunnerFailureWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as Application
        val notifier = RunnerFailureNotifier(app)
        val watched = notifier.watch()
        val secrets = SecretStore(app)
        val trust = TrustStore(app)
        val profiles = ProfileStore(app).load().filter { watched.watching(it.id) }
        var asked = 0
        var failed = 0
        // A GitHub runner manager signs with its paired secret; nothing else to store.
        profiles.filter { it.type == ServerType.RUNNER_MANAGER && it.deviceName.isNotBlank() }.forEach { p ->
            val secret = secrets.load(p.id, SecretKind.CLAUDE_DEVICE) ?: return@forEach
            asked++
            runCatching {
                RunnerFailureNotifier.check(RunnersClient.signed(p.host, p.port, p.deviceName, secret), p, notifier)
            }.onFailure { failed++; AppLog.warn("runner-alerts", "Couldn't check ${p.displayName}", it) }
        }
        profiles
            .filter { it.type == ServerType.PROXMOX }
            .forEach { p ->
                val creds = if (p.usesApiToken) {
                    secrets.load(p.id, SecretKind.API_TOKEN)?.let { ProxmoxCredentials.ApiToken(p.apiTokenId.trim(), it) }
                } else {
                    secrets.load(p.id, SecretKind.PASSWORD)?.takeIf { p.rememberPassword }
                        ?.let { ProxmoxCredentials.Password(p.proxmoxUser, it) }
                } ?: return@forEach
                val pin = trust.fingerprintFor(TrustStore.tlsId(p.host, p.port))
                asked++
                runCatching {
                    RunnerFailureNotifier.check(RunnersClient(ProxmoxClient(p.host, p.port, creds, pin), p.host, p.runnersPort), p, notifier)
                }.onFailure { failed++; AppLog.warn("runner-alerts", "Couldn't check ${p.displayName}", it) }
            }
        if (asked > 0) AppLog.info("runner-alerts", "Background check: $asked asked, $failed unreachable")
        Result.success()
    }

    companion object {
        private const val WORK = "runner-failures"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<RunnerFailureWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            // WorkManager isn't set up in every test environment; alerts are a bonus, never a crash.
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
            }
        }
    }
}
