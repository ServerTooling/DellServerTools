package com.lilayam.dellservertools.desktop.update

import com.lilayam.dellservertools.core.logs.AppLog
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object BuildInfo {
    val version: String by lazy {
        BuildInfo::class.java.getResourceAsStream("/app-version.txt")?.bufferedReader()?.use { it.readText().trim() } ?: "0.0.0"
    }
}

data class UpdateState(
    val installedVersion: String = "",
    val available: WindowsRelease? = null,
    val checking: Boolean = false,
    /** Download progress 0..1, -1 when the size is unknown, null when not downloading. */
    val progress: Float? = null,
    val error: String? = null,
    /** "Up to date", or how the last install went; shown until dismissed. */
    val message: String? = null,
)

/**
 * Android's updater for the desktop: checks this app's own releases (`windows-v*`, or `linux-v*` on Linux) when the app
 * starts and every few hours while it sits in the tray (a desktop app can run for weeks), and on request downloads the
 * package and installs it quietly. Windows: the app exits, a small PowerShell waits for it, runs msiexec without UI
 * (the MSI installs per user, so no admin prompt) and starts the new version. Linux: [LinuxUpdate] unpacks it into the
 * per-user install and restarts. The result is read back at the next start.
 */
class UpdateController(
    private val scope: CoroutineScope,
    private val installed: String = BuildInfo.version,
    private val check: (String) -> WindowsRelease? = {
        if (com.lilayam.dellservertools.desktop.linux.LinuxInstall.isLinux) LinuxUpdate.checkForUpdate(it) else WindowsUpdate.checkForUpdate(it)
    },
    private val download: (WindowsRelease, File, (Float) -> Unit) -> Unit = { r, f, p -> WindowsUpdate.download(r, f, p) },
    private val launch: (File) -> Unit = { if (com.lilayam.dellservertools.desktop.linux.LinuxInstall.isLinux) LinuxUpdate.install(it) else WindowsUpdate.launchInstaller(it) },
    private val downloadDir: File = File(System.getProperty("java.io.tmpdir"), "DellServerTools-update"),
    private val now: () -> Long = System::currentTimeMillis,
    /** Tray notifications: a newly found version, and the answer to a check started from the tray. */
    private val announce: (String) -> Unit = {},
    /** The download's file name: Linux's tarball or Windows' MSI (the default [check] and [launch] follow the OS too). */
    private val linux: Boolean = com.lilayam.dellservertools.desktop.linux.LinuxInstall.isLinux,
) {
    private val _state = MutableStateFlow(UpdateState(installedVersion = installed, message = lastInstallResult()))
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    @Volatile private var lastCheck = 0L
    @Volatile private var announced: List<Int>? = null
    private var periodic: Job? = null

    /** Checks unless one ran within [CHECK_EVERY_MS]; what the Servers screen and the tray timer call. */
    fun checkIfDue() {
        if (lastCheck == 0L || now() - lastCheck >= CHECK_EVERY_MS) checkNow(manual = false)
    }

    /** Checks every hour whether a check is due, for as long as the app runs. */
    fun startPeriodic() {
        if (periodic != null) return
        periodic = scope.launch {
            while (isActive) {
                checkIfDue()
                delay(TICK_MS)
            }
        }
    }

    /**
     * [manual]: the user asked, so "up to date" and failures are shown (an automatic check that fails offline isn't
     * worth interrupting anyone for, as on Android). [fromTray]: the answer also goes to a tray notification.
     */
    fun checkNow(manual: Boolean = true, fromTray: Boolean = false) {
        if (_state.value.checking || _state.value.progress != null) return
        lastCheck = now()
        _state.update { it.copy(checking = true, error = null, message = if (manual) null else it.message) }
        scope.launch(Dispatchers.IO) {
            runCatching { check(installed) }
                .onSuccess { r ->
                    _state.update {
                        it.copy(checking = false, available = r, message = if (manual && r == null) UP_TO_DATE else it.message)
                    }
                    when {
                        r != null && (fromTray || r.version != announced) -> {
                            announced = r.version
                            announce("Version ${r.displayName} is available. Open the app and press Update on the Servers screen.")
                        }
                        fromTray -> announce(UP_TO_DATE)
                    }
                }
                .onFailure { e ->
                    AppLog.warn("update", "Update check failed", e)
                    _state.update { it.copy(checking = false, error = if (manual) "Update check failed: ${e.message}" else null) }
                    if (fromTray) announce("Update check failed: ${e.message}")
                }
        }
    }

    /** "Later": hides the banner until the next check. */
    fun dismiss() = _state.update { it.copy(available = null) }

    fun clearMessage() = _state.update { it.copy(message = null, error = null) }

    /** Downloads the available release, verifies it, hands it to the quiet installer and [exit]s so files can be replaced. */
    fun install(exit: () -> Unit) {
        val release = _state.value.available ?: return
        if (_state.value.progress != null) return
        _state.update { it.copy(progress = -1f, error = null, message = null) }
        scope.launch(Dispatchers.IO) {
            val file = File(downloadDir, if (linux) LinuxUpdate.fileName(release) else "DellServerTools-${release.displayName}.msi")
            runCatching {
                download(release, file) { p -> _state.update { it.copy(progress = p) } }
                downloadDir.mkdirs()
                File(downloadDir, WindowsUpdate.RESULT_FILE).writeText("${release.displayName} pending\n")
                launch(file)
            }.onSuccess {
                AppLog.info("update", "Installing ${release.displayName}; the app restarts")
                exit()
            }.onFailure { e ->
                AppLog.error("update", "Update failed", e)
                _state.update { it.copy(progress = null, error = "Update failed: ${e.message}") }
            }
        }
    }

    /** What the quiet installer wrote for the last update ("<version> <msiexec exit code>"), read once and removed. */
    private fun lastInstallResult(): String? {
        val file = File(downloadDir, WindowsUpdate.RESULT_FILE)
        val text = runCatching { file.readText().trim() }.getOrNull() ?: return null
        file.delete()
        val version = text.substringBefore(' ')
        val code = text.substringAfter(' ', "").trim()
        return when {
            code == "0" || code == "3010" ->
                if (version == installed) "Updated to version $version." else null
            code == "pending" || code.isEmpty() -> "The update to $version did not finish. Check for updates to try again."
            code == "1602" -> "The update to $version was cancelled."
            else -> {
                AppLog.warn("update", "Installing $version failed: Windows Installer code $code")
                "The update to $version failed (Windows Installer code $code). Its log is in ${downloadDir.path}."
            }
        }
    }

    companion object {
        const val UP_TO_DATE = "The app is up to date."
        const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L
        private const val TICK_MS = 60 * 60 * 1000L
    }
}
