package com.lilayam.dellservertools.desktop.update

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

object BuildInfo {
    val version: String by lazy {
        BuildInfo::class.java.getResourceAsStream("/app-version.txt")?.bufferedReader()?.use { it.readText().trim() } ?: "0.0.0"
    }
}

data class UpdateState(
    val available: WindowsRelease? = null,
    val checking: Boolean = false,
    val progress: Float? = null,
    val error: String? = null,
)

/** Checks the app's own `windows-v*` releases and, on request, downloads the MSI and starts the installer. */
class UpdateController(
    private val scope: CoroutineScope,
    private val installed: String = BuildInfo.version,
    private val check: (String) -> WindowsRelease? = { WindowsUpdate.checkForUpdate(it) },
    private val download: (WindowsRelease, File, (Float) -> Unit) -> Unit = { r, f, p -> WindowsUpdate.download(r, f, p) },
    private val launch: (File) -> Unit = { WindowsUpdate.launchInstaller(it) },
    private val downloadDir: File = File(System.getProperty("java.io.tmpdir"), "DellServerTools-update"),
) {
    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    fun checkNow() {
        if (_state.value.checking) return
        _state.update { it.copy(checking = true, error = null) }
        scope.launch(Dispatchers.IO) {
            runCatching { check(installed) }
                .onSuccess { r -> _state.update { it.copy(checking = false, available = r) } }
                .onFailure { e ->
                    com.lilayam.dellservertools.core.logs.AppLog.warn("update", "Update check failed", e)
                    _state.update { it.copy(checking = false, error = "Update check failed: ${e.message}") }
                }
        }
    }

    /** Downloads the available release, verifies it, and starts msiexec; [exit] then closes the app so files can be replaced. */
    fun install(exit: () -> Unit) {
        val release = _state.value.available ?: return
        _state.update { it.copy(progress = 0f, error = null) }
        scope.launch(Dispatchers.IO) {
            val file = File(downloadDir, "DellServerTools-${release.displayName}.msi")
            runCatching {
                download(release, file) { p -> _state.update { it.copy(progress = p) } }
                launch(file)
            }.onSuccess {
                _state.update { it.copy(progress = null) }
                exit()
            }.onFailure { e ->
                com.lilayam.dellservertools.core.logs.AppLog.error("update", "Update failed", e)
                _state.update { it.copy(progress = null, error = "Update failed: ${e.message}") }
            }
        }
    }
}
