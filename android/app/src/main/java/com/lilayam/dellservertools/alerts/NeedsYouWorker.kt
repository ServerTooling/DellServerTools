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
import com.lilayam.dellservertools.BuildConfig
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.ui.ProfileStore
import com.lilayam.dellservertools.ui.SecretKind
import com.lilayam.dellservertools.ui.SecretStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The background poll behind the Claude alerts: there is no backend to push from, so every paired Linux PC is asked
 * `sessions/state` about every 15 minutes (WorkManager's shortest period; the Control Deck polls faster while open).
 */
class NeedsYouWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as Application
        val secrets = SecretStore(app)
        val notifier = NeedsYouNotifier(app)
        var asked = 0
        var failed = 0
        ProfileStore(app).load()
            .filter { it.type == ServerType.LINUX_CLAUDE && it.deviceName.isNotBlank() }
            .forEach { p ->
                val secret = secrets.load(p.id, SecretKind.CLAUDE_DEVICE) ?: return@forEach
                // One PC off or unreachable must not keep the others from being asked; the next run tries again.
                asked++
                runCatching {
                    NeedsYouNotifier.poll(ClaudeHostClient(p.host, p.port, p.deviceName, secret,
                        appVersion = BuildConfig.VERSION_NAME), p, notifier)
                }.onFailure { failed++; AppLog.warn("needs-you", "Couldn't ask ${p.displayName}", it) }
            }
        if (asked > 0) AppLog.info("needs-you", "Background check: $asked asked, $failed unreachable")
        Result.success()
    }

    companion object {
        private const val WORK = "claude-needs-you"

        /** Starts the periodic poll once (kept across app starts and reboots by WorkManager). */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<NeedsYouWorker>(15, TimeUnit.MINUTES)
                // The Control Deck that scheduled it is polling already.
                .setInitialDelay(15, TimeUnit.MINUTES)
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
