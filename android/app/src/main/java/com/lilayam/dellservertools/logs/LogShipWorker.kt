package com.lilayam.dellservertools.logs

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lilayam.dellservertools.core.JsonFileStore
import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.core.logs.LogLevel
import com.lilayam.dellservertools.core.logs.LogShipper
import com.lilayam.dellservertools.core.logs.LogSpool
import com.lilayam.dellservertools.core.logs.ShipResult
import com.lilayam.dellservertools.ui.LokiStore
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Sends the app's log to Loki: every 15 minutes, and a minute after an error (several errors make one send). */
class LogShipWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        ship(applicationContext as Application)
        Result.success()
    }

    companion object {
        private const val PERIODIC = "loki-logs"
        private const val SOON = "loki-logs-soon"

        /** The phone's model names the stream (`host`), like a PC's hostname does for its agent. */
        val host: String get() = Build.MODEL.orEmpty().ifBlank { "android" }.replace(Regex("[^A-Za-z0-9 ._-]"), "").take(40)

        fun spool(context: Context) = LogSpool(JsonFileStore(File(context.filesDir, "logs/app-log.json")))

        private val shipping = Any()

        /** One round now (the Logs screen's Send now, and the worker); one at a time, so no batch goes twice. */
        fun ship(app: Application): ShipResult = synchronized(shipping) {
            val store = LokiStore(app)
            val r = LogShipper(AppLog.spool ?: spool(app), host).shipOnce(store.load())
            if (store.enabled) store.noteResult(r, System.currentTimeMillis())
            r
        }

        /** Hooks the log up at app start: the spool, the crash handler, and sends that follow errors. */
        fun install(app: Application) {
            AppLog.spool = spool(app)
            val store = LokiStore(app)
            AppLog.onRecord = { level -> if (level != LogLevel.INFO && store.enabled) shipSoon(app) }
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                // Written to the file before the process dies; it goes to Loki on the next start or run.
                runCatching { AppLog.crash(t.name, e) }
                previous?.uncaughtException(t, e)
            }
            if (store.enabled) schedule(app)
        }

        /** Starts the periodic send once (WorkManager keeps it across app starts and reboots). */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<LogShipWorker>(15, TimeUnit.MINUTES)
                .setConstraints(online())
                .build()
            // WorkManager isn't set up in every test environment; logs are a bonus, never a crash.
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
            }
            shipSoon(context)
        }

        fun shipSoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<LogShipWorker>()
                .setInitialDelay(1, TimeUnit.MINUTES)
                .setConstraints(online())
                .build()
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(SOON, ExistingWorkPolicy.KEEP, request)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                val wm = WorkManager.getInstance(context.applicationContext)
                wm.cancelUniqueWork(PERIODIC)
                wm.cancelUniqueWork(SOON)
            }
        }

        private fun online() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    }
}
