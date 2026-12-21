package com.lilayam.dellservertools.desktop.logs

import com.lilayam.dellservertools.core.MemoryTextStore
import com.lilayam.dellservertools.core.JsonFileStore
import com.lilayam.dellservertools.core.logs.AppLog
import com.lilayam.dellservertools.core.logs.LogLevel
import com.lilayam.dellservertools.core.logs.LogShipper
import com.lilayam.dellservertools.core.logs.LogSpool
import com.lilayam.dellservertools.core.logs.LokiSettings
import com.lilayam.dellservertools.core.logs.ShipResult
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The app's log for Grafana Loki on Windows and Linux: Android's LogShipWorker without WorkManager. While the app runs it sends
 * every 15 minutes and a minute after an error (several errors make one send); lines written while it was closed or
 * offline wait in the spool file and go with the next send. The crash handler writes the trace before the app dies.
 */
class DesktopLogs(
    val spool: LogSpool,
    val store: LokiStore,
    private val host: String = computerName(),
    private val send: ((LokiSettings, String) -> Int)? = null,
    private val periodMs: Long = PERIOD_MS,
    private val soonMs: Long = SOON_MS,
) {
    private var scope: CoroutineScope? = null
    private var periodic: Job? = null
    @Volatile private var soon: Job? = null
    private val shipping = Any()

    /** Hooks [AppLog] up: the spool, the crash handler and the sends that follow errors. */
    fun install(scope: CoroutineScope) {
        this.scope = scope
        AppLog.spool = spool
        AppLog.onRecord = { level -> if (level != LogLevel.INFO && store.enabled) shipSoon() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { AppLog.crash(t.name, e) }
            previous?.uncaughtException(t, e)
        }
        if (store.enabled) schedule()
    }

    /** One round now (the Logs screen's Send now, and the timers); one at a time, so no batch goes twice. */
    fun ship(): ShipResult = synchronized(shipping) {
        val shipper = if (send != null) LogShipper(spool, host, send) else LogShipper(spool, host)
        val r = shipper.shipOnce(store.load())
        if (store.enabled) store.noteResult(r, System.currentTimeMillis())
        r
    }

    /** Starts the periodic send (and one soon), once. */
    fun schedule() {
        val s = scope ?: return
        if (periodic?.isActive != true) {
            periodic = s.launch(Dispatchers.IO) {
                while (isActive) {
                    delay(periodMs)
                    if (store.enabled) runCatching { ship() }
                }
            }
        }
        shipSoon()
    }

    fun shipSoon() {
        val s = scope ?: return
        if (soon?.isActive == true) return
        soon = s.launch(Dispatchers.IO) {
            delay(soonMs)
            if (store.enabled) runCatching { ship() }
        }
    }

    fun cancel() {
        periodic?.cancel()
        soon?.cancel()
        periodic = null
        soon = null
    }

    companion object {
        const val PERIOD_MS = 15 * 60_000L
        const val SOON_MS = 60_000L

        /** The computer's name labels the stream (`host`), like a PC's hostname does for its agent. */
        fun computerName(): String = (System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
            ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull().orEmpty())
            .replace(Regex("[^A-Za-z0-9 ._-]"), "").take(40)
            .ifBlank { if (com.lilayam.dellservertools.desktop.linux.LinuxInstall.isLinux) "linux" else "windows" }

        fun spoolFor(dataDir: File?): LogSpool =
            LogSpool(dataDir?.let { JsonFileStore(File(it, "logs/app-log.json")) } ?: MemoryTextStore())
    }
}
