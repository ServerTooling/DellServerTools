package com.lilayam.dellservertools.desktop

import com.jcraft.jsch.JSchException
import com.lilayam.dellservertools.core.ConnectionSettings
import com.lilayam.dellservertools.core.ScriptUpload
import com.lilayam.dellservertools.core.HostKeyStore
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.SshShellSession
import com.lilayam.dellservertools.core.TerminalEmulator
import com.lilayam.dellservertools.core.UnknownHostKeyException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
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

enum class ConnectionStatus { DISCONNECTED, CONNECTING, CONNECTED }

data class FingerprintPrompt(val fingerprint: String, val changed: Boolean)

data class TerminalUiState(
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val error: String? = null,
    val hostKeyPrompt: FingerprintPrompt? = null,
    val lines: List<String> = emptyList(),
    val message: String? = null,
)

/** One interactive SSH shell (iDRAC6 or the Proxmox host) and its VT100 screen. */
class TerminalController(
    private val scope: CoroutineScope,
    private val hostKeys: HostKeyStore,
    private val columns: Int = 100,
    private val rows: Int = 32,
) {
    private val terminal = TerminalEmulator(columns, rows)
    private val _state = MutableStateFlow(TerminalUiState())
    val state: StateFlow<TerminalUiState> = _state.asStateFlow()

    private var session: SshShellSession? = null
    private var readerJob: Job? = null
    private var refreshJob: Job? = null
    private var target: Pair<ServerProfile, String>? = null

    @Volatile
    private var dirty = false

    fun connect(profile: ServerProfile, password: String, approvedFingerprint: String? = null) {
        if (_state.value.status != ConnectionStatus.DISCONNECTED) return
        target = profile to password
        val settings = when (profile.type) {
            ServerType.IDRAC6 -> ConnectionSettings(profile.host, profile.port, profile.username, password)
            else -> ConnectionSettings(profile.host, profile.sshPort, profile.sshUsername, password)
        }
        _state.update { it.copy(status = ConnectionStatus.CONNECTING, error = null, hostKeyPrompt = null) }
        // The iDRAC6's legacy SSH algorithms are enabled for iDRAC profiles only, never for the Proxmox host.
        val next = SshShellSession(settings, hostKeys, approvedFingerprint, legacyAlgorithms = profile.type == ServerType.IDRAC6)
        session = next
        readerJob = scope.launch(Dispatchers.IO) {
            val input = try {
                next.connect(columns, rows)
            } catch (e: UnknownHostKeyException) {
                next.disconnect()
                _state.update {
                    it.copy(status = ConnectionStatus.DISCONNECTED, hostKeyPrompt = FingerprintPrompt(e.fingerprint, e.changed))
                }
                return@launch
            } catch (e: Exception) {
                next.disconnect()
                _state.update { it.copy(status = ConnectionStatus.DISCONNECTED, error = describeError(e, profile)) }
                return@launch
            }
            terminal.feed("Connected to ${settings.username}@${settings.host}\r\n")
            dirty = true
            _state.update { it.copy(status = ConnectionStatus.CONNECTED) }
            startRefreshing()
            val buffer = ByteArray(8192)
            try {
                while (isActive) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) {
                        terminal.feed(buffer, 0, n)
                        dirty = true
                    }
                }
            } catch (_: Exception) {
                // Dropped; reported below.
            }
            if (session === next) {
                terminal.feed("\r\n[Disconnected]\r\n")
                next.disconnect()
                session = null
                publish()
                _state.update { it.copy(status = ConnectionStatus.DISCONNECTED) }
            }
        }
    }

    fun reconnect() {
        val (profile, password) = target ?: return
        connect(profile, password)
    }

    fun acceptHostKey() {
        val prompt = _state.value.hostKeyPrompt ?: return
        val (profile, password) = target ?: return
        _state.update { it.copy(hostKeyPrompt = null) }
        connect(profile, password, prompt.fingerprint)
    }

    fun rejectHostKey() = _state.update { it.copy(hostKeyPrompt = null, error = "Host key not trusted.") }

    fun disconnect() {
        val current = session ?: return
        session = null
        readerJob?.cancel()
        refreshJob?.cancel()
        scope.launch(Dispatchers.IO) { current.disconnect() }
        terminal.feed("\r\n[Disconnected]\r\n")
        publish()
        _state.update { it.copy(status = ConnectionStatus.DISCONNECTED) }
    }

    fun sendLine(text: String) = sendRaw(text + "\r")

    fun sendRaw(text: String) {
        val current = session ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { current.send(text) }.onFailure { e -> _state.update { it.copy(message = "Send failed: ${e.message}") } }
        }
    }

    /** "Paste script": saves [script] as [path] on the host, then runs it (or lists the file) in the shell. */
    fun saveScript(path: String, script: String, args: String, run: Boolean) {
        val current = session ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { current.upload(path, ScriptUpload.normalize(script).toByteArray(Charsets.UTF_8)) }
                .onSuccess {
                    val line = if (run) ScriptUpload.runLine(path, args) else ScriptUpload.showLine(path)
                    runCatching { current.send(line + "\r") }
                }
                .onFailure { e -> _state.update { it.copy(message = "Saving the script failed: ${e.message}") } }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    fun copyableOutput(): String = terminal.snapshot().text()

    private fun startRefreshing() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            while (isActive) {
                if (dirty) publish()
                delay(REFRESH_MS)
            }
        }
    }

    private fun publish() {
        dirty = false
        val lines = terminal.snapshot().lines
        _state.update { it.copy(lines = lines) }
    }

    private fun describeError(e: Throwable, profile: ServerProfile): String {
        val causes = generateSequence(e) { it.cause }.toList()
        val what = if (profile.type == ServerType.IDRAC6) "the iDRAC" else "the Proxmox host"
        return when {
            causes.any { it is UnknownHostException } -> "Unknown host. Check the address."
            causes.any { it is SocketTimeoutException } -> "Timed out. Is this PC on the same network as $what, and is SSH enabled?"
            causes.any { it is ConnectException } -> "Connection refused. Is SSH enabled on $what?"
            e is JSchException && e.message?.contains("Auth", ignoreCase = true) == true ->
                "Login failed. Check the username and password."
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    private companion object {
        const val REFRESH_MS = 50L
    }
}
