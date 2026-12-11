package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.logs.AppLog
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jcraft.jsch.JSchException
import com.lilayam.dellservertools.core.ConnectionSettings
import com.lilayam.dellservertools.core.IdracCommands
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ScriptUpload
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.SshShellSession
import com.lilayam.dellservertools.core.TerminalEmulator
import com.lilayam.dellservertools.core.UnknownHostKeyException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class ConnectionStatus { DISCONNECTED, CONNECTING, CONNECTED }

data class FingerprintPrompt(val fingerprint: String, val changed: Boolean)

data class TerminalUiState(
    val profileId: String? = null,
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val error: String? = null,
    /** Login was rejected; the stored/typed password is probably wrong. */
    val authFailed: Boolean = false,
    val hostKeyPrompt: FingerprintPrompt? = null,
    /** The connection was up and then lost without the user disconnecting (e.g. while the app was in the background). */
    val dropped: Boolean = false,
    val lines: List<String> = emptyList(),
    val message: String? = null,
)

/** One interactive SSH shell (iDRAC6 or Proxmox host) and its screen. */
class TerminalViewModel(application: Application) : AndroidViewModel(application) {
    private val trust = TrustStore(application)
    private var terminal = TerminalEmulator(columns = COLUMNS, rows = ROWS)

    private val _state = MutableStateFlow(TerminalUiState())
    val state: StateFlow<TerminalUiState> = _state.asStateFlow()

    private var session: SshShellSession? = null
    private var lastTarget: Pair<ServerProfile, String>? = null
    private var readerJob: Job? = null
    private var refreshJob: Job? = null

    @Volatile
    private var dirty = false

    @Volatile
    private var connectedAt = 0L

    private val consoleKeysLock = Mutex()
    private val pendingConsoleKeys = StringBuilder()

    /**
     * Sends keys to the server itself through the iDRAC serial console: connects if needed and
     * attaches with `console com2` when the iDRAC prompt is showing. They reach the BIOS only if
     * its console redirection is on.
     */
    fun sendToServerConsole(profile: ServerProfile, password: String, keys: String) {
        synchronized(pendingConsoleKeys) { pendingConsoleKeys.append(keys) }
        ensureConnected(profile, password)
        viewModelScope.launch(Dispatchers.IO) { consoleKeysLock.withLock { flushConsoleKeys(profile.id) } }
    }

    private suspend fun flushConsoleKeys(profileId: String) {
        fun takePending() = synchronized(pendingConsoleKeys) {
            pendingConsoleKeys.toString().also { pendingConsoleKeys.setLength(0) }
        }

        // Wait for the connection (and the first iDRAC prompt) to come up.
        val deadline = System.currentTimeMillis() + CONSOLE_CONNECT_TIMEOUT_MS
        while (true) {
            val s = _state.value
            val ready = s.profileId == profileId && s.status == ConnectionStatus.CONNECTED &&
                (IdracCommands.isAtIdracPrompt(terminal.snapshot().lines) ||
                    System.currentTimeMillis() - connectedAt > PROMPT_WAIT_MS)
            if (ready) break
            if (s.profileId != profileId || s.hostKeyPrompt != null || s.authFailed ||
                (s.status == ConnectionStatus.DISCONNECTED && s.error != null) ||
                System.currentTimeMillis() > deadline
            ) {
                takePending()
                return
            }
            delay(200)
        }
        val current = session ?: return
        val keys = takePending()
        if (keys.isEmpty()) return
        runCatching {
            if (IdracCommands.isAtIdracPrompt(terminal.snapshot().lines)) {
                current.send(IdracCommands.serialConsole.command + "\r")
                delay(IdracCommands.SERIAL_CONSOLE_WAKE_DELAY_MS)
            }
            current.send(keys)
        }.onFailure { e -> _state.update { it.copy(message = "Send failed: ${e.message}") } }
    }

    /** Connects unless already connected/connecting to this same server. */
    fun ensureConnected(profile: ServerProfile, password: String) {
        val s = _state.value
        if (s.profileId == profile.id && s.status != ConnectionStatus.DISCONNECTED) return
        if (s.profileId == profile.id && s.hostKeyPrompt != null) return
        if (s.profileId == profile.id && s.authFailed) return
        connect(profile, password)
    }

    fun connect(profile: ServerProfile, password: String, approvedFingerprint: String? = null) {
        if (_state.value.profileId != profile.id) {
            closeSession()
            terminal = TerminalEmulator(columns = COLUMNS, rows = ROWS)
            _state.value = TerminalUiState(profileId = profile.id)
        } else if (_state.value.status != ConnectionStatus.DISCONNECTED) {
            return
        }
        lastTarget = profile to password
        val settings = when (profile.type) {
            ServerType.IDRAC6 -> ConnectionSettings(profile.host, profile.port, profile.username, password)
            // A Linux PC (Claude) or runner manager has no shell in the app; it never gets here.
            ServerType.PROXMOX, ServerType.LINUX_CLAUDE, ServerType.RUNNER_MANAGER ->
                ConnectionSettings(profile.host, profile.sshPort, profile.sshUsername, password)
        }
        _state.update {
            it.copy(status = ConnectionStatus.CONNECTING, error = null, authFailed = false, hostKeyPrompt = null, dropped = false)
        }

        val newSession = SshShellSession(
            settings = settings,
            hostKeys = trust,
            approvedFingerprint = approvedFingerprint,
            legacyAlgorithms = profile.type == ServerType.IDRAC6,
        )
        session = newSession
        val term = terminal
        readerJob = viewModelScope.launch(Dispatchers.IO) {
            val input = try {
                newSession.connect(COLUMNS, ROWS)
            } catch (e: UnknownHostKeyException) {
                newSession.disconnect()
                _state.update {
                    it.copy(
                        status = ConnectionStatus.DISCONNECTED,
                        hostKeyPrompt = FingerprintPrompt(e.fingerprint, e.changed),
                    )
                }
                return@launch
            } catch (e: Exception) {
                newSession.disconnect()
                val authFailed = e is JSchException && e.message?.contains("Auth", ignoreCase = true) == true
                _state.update {
                    it.copy(status = ConnectionStatus.DISCONNECTED, error = describeError(e, profile), authFailed = authFailed)
                }
                return@launch
            }

            term.feed("Connected to ${settings.username}@${settings.host}\r\n")
            dirty = true
            connectedAt = System.currentTimeMillis()
            _state.update { it.copy(status = ConnectionStatus.CONNECTED) }
            startRefreshing()

            val buffer = ByteArray(8192)
            try {
                while (isActive) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) {
                        term.feed(buffer, 0, n)
                        dirty = true
                    }
                }
            } catch (_: Exception) {
                // Connection dropped; reported below.
            }
            if (session === newSession) {
                term.feed("\r\n[Disconnected]\r\n")
                dirty = true
                newSession.disconnect()
                session = null
                _state.update { it.copy(status = ConnectionStatus.DISCONNECTED, dropped = true) }
            }
        }
    }

    fun reconnect() {
        val (profile, password) = lastTarget ?: return
        connect(profile, password)
    }

    fun acceptHostKey() {
        val prompt = _state.value.hostKeyPrompt ?: return
        val (profile, password) = lastTarget ?: return
        _state.update { it.copy(hostKeyPrompt = null) }
        connect(profile, password, approvedFingerprint = prompt.fingerprint)
    }

    fun rejectHostKey() = _state.update { it.copy(hostKeyPrompt = null, error = "Host key not trusted.") }

    fun disconnect() {
        if (session == null) return
        closeSession()
        terminal.feed("\r\n[Disconnected]\r\n")
        dirty = true
        _state.update { it.copy(status = ConnectionStatus.DISCONNECTED) }
    }

    private fun closeSession() {
        val current = session ?: return
        session = null
        readerJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) { current.disconnect() }
    }

    /** Types a line followed by Enter. */
    fun sendLine(text: String) = sendRaw(text + "\r")

    fun sendRaw(text: String, delayMs: Long = 0) {
        val current = session ?: return
        viewModelScope.launch(Dispatchers.IO) {
            if (delayMs > 0) delay(delayMs)
            runCatching { current.send(text) }.onFailure { e ->
                _state.update { it.copy(message = "Send failed: ${e.message}") }
            }
        }
    }

    /** "Paste script": saves [script] as [path] on the host, then runs it (or lists the file) in the shell. */
    fun saveScript(path: String, script: String, args: String, run: Boolean) {
        val current = session ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { current.upload(path, ScriptUpload.normalize(script).toByteArray(Charsets.UTF_8)) }
                .onSuccess {
                    val line = if (run) ScriptUpload.runLine(path, args) else ScriptUpload.showLine(path)
                    runCatching { current.send(line + "\r") }
                }
                .onFailure { e -> _state.update { it.copy(message = "Saving the script failed: ${e.message}") } }
        }
    }

    fun clear() {
        terminal.clear()
        publish()
    }

    fun copyableOutput(): String = terminal.snapshot().text()

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun startRefreshing() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            while (isActive) {
                if (dirty) publish()
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }

    private fun publish() {
        dirty = false
        val lines = terminal.snapshot().lines
        _state.update { it.copy(lines = lines) }
    }

    private fun describeError(e: Throwable, profile: ServerProfile): String =
        describeErrorText(e, profile).also { AppLog.shown("ssh", it, e) }

    private fun describeErrorText(e: Throwable, profile: ServerProfile): String {
        val causes = generateSequence(e) { it.cause }.toList()
        val what = if (profile.type == ServerType.IDRAC6) "the iDRAC" else "the Proxmox host"
        return when {
            causes.any { it is UnknownHostException } -> "Unknown host. Check the address."
            causes.any { it is SocketTimeoutException } ->
                "Timed out. Is the phone on the same network as $what, and is SSH enabled?"
            causes.any { it is NoRouteToHostException } -> "No route to $what. Check Wi-Fi / VPN."
            causes.any { it is ConnectException } -> if (profile.type == ServerType.IDRAC6) {
                "Connection refused. Enable SSH on the iDRAC (Remote Access > Network/Security > Services)."
            } else {
                "Connection refused on SSH port ${profile.sshPort}."
            }
            e is JSchException && e.message?.contains("Auth", ignoreCase = true) == true -> if (profile.type == ServerType.IDRAC6) {
                "Login failed. Check the iDRAC username and password (not the numbers from the .jnlp file)."
            } else {
                "Login failed. Check the username and password (root SSH login must be allowed)."
            }
            e is JSchException && e.message?.contains("Algorithm negotiation fail", ignoreCase = true) == true ->
                "SSH algorithm negotiation failed: ${e.message}"
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    override fun onCleared() {
        session?.disconnect()
        session = null
        super.onCleared()
    }

    companion object {
        const val COLUMNS = 80
        const val ROWS = 25
        private const val REFRESH_INTERVAL_MS = 60L
        private const val CONSOLE_CONNECT_TIMEOUT_MS = 25_000L
        /** How long to wait for the iDRAC's first prompt after connecting. */
        private const val PROMPT_WAIT_MS = 4_000L
    }
}
