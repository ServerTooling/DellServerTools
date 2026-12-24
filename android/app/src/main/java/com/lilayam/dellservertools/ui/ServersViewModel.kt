package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.core.logs.AppLog
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lilayam.dellservertools.BuildConfig
import com.lilayam.dellservertools.core.JnlpParser
import com.lilayam.dellservertools.alerts.NeedsYouNotifier
import com.lilayam.dellservertools.core.claude.AlertOpen
import com.lilayam.dellservertools.core.claude.AlertRef
import com.lilayam.dellservertools.core.claude.AlertRouting
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.Reachability
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.proxmox.FirewallScope
import com.lilayam.dellservertools.core.proxmox.GuestType
import com.lilayam.dellservertools.core.proxmox.RunnersApiException
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Home : Screen
    data class Edit(val profile: ServerProfile, val isNew: Boolean) : Screen
    data class Terminal(val profileId: String, val initialCommand: String? = null) : Screen
    data class IdracScreen(val profileId: String) : Screen
    data class Proxmox(val profileId: String) : Screen
    data class Node(val profileId: String, val node: String) : Screen
    data class Storage(val profileId: String, val node: String, val storage: String) : Screen
    /** Add a storage ([storage] null) or edit one. */
    data class StorageForm(val profileId: String, val node: String, val storage: String?) : Screen
    data class Prune(val profileId: String, val node: String, val storage: String) : Screen
    data class CreateCt(val profileId: String, val node: String) : Screen
    data class CreateVm(val profileId: String, val node: String) : Screen
    data class EditGuest(val profileId: String, val node: String, val type: GuestType, val vmid: Int, val name: String) : Screen
    data class CloneGuest(val profileId: String, val node: String, val type: GuestType, val vmid: Int, val name: String) : Screen
    /** Restore a backup; [vmid] lists only that guest's backups, [volid] preselects one. */
    data class Restore(val profileId: String, val node: String, val vmid: Int? = null, val volid: String? = null) : Screen
    data class Guest(val profileId: String, val node: String, val type: GuestType, val vmid: Int, val name: String) : Screen
    data class Tasks(val profileId: String) : Screen
    data class BackupJobs(val profileId: String) : Screen
    data class Firewall(val profileId: String, val scope: FirewallScope) : Screen
    data class Permissions(val profileId: String) : Screen

    /** Graphs of a node, or of one of its guests ([guestType] and [vmid]) or storages. */
    data class Graphs(
        val profileId: String,
        val node: String,
        val title: String,
        val guestType: GuestType? = null,
        val vmid: Int? = null,
        val storage: String? = null,
    ) : Screen
    data class NodeSystem(val profileId: String, val node: String) : Screen
    data class BackupJobEdit(val profileId: String, val id: String?) : Screen
    data class Runners(val profileId: String) : Screen
    /** A Linux PC's Claude Remote Control folders (the Benchyard Agent). */
    data class ClaudeHost(val profileId: String) : Screen

    /** The assistant's memory on a Linux PC (agent feature `memory`). */
    data class Memory(val profileId: String, val open: String? = null) : Screen

    /** The phone's own reminders (not tied to any device). */
    data object Reminders : Screen

    /** Where the app's and the Linux PCs' logs go (Grafana Loki). */
    data object Logs : Screen

    /** Search over a Linux PC's conversations and memory notes (agent feature `search`). */
    data class Search(val profileId: String) : Screen

    /** Specs and builds on a Linux PC (agent feature `runs`), or straight at one build. */
    data class Builds(val profileId: String, val runId: String? = null) : Screen
    /** Text shared to the app, to be saved as a memory; no profile yet, the screen picks the PC. */
    data class MemoryShare(val text: String, val subject: String? = null) : Screen

    /** In-app chat with Claude in a folder of a Linux PC; [speak] opens speak mode, [new] a new conversation. */
    data class ClaudeChat(val profileId: String, val folder: String, val speak: Boolean = false,
                          val target: ChatTarget = ChatTarget.Last) : Screen
    data class TaskLog(val profileId: String, val node: String, val upid: String, val title: String) : Screen
    /** A QEMU VM's screen in the app's own VNC viewer. */
    data class VmConsole(val profileId: String, val node: String, val vmid: Int, val name: String) : Screen

    /** The node's shell ([vmid] null) or a container's console, over Proxmox's termproxy like the web UI's. */
    data class ProxmoxShell(val profileId: String, val node: String, val vmid: Int?, val title: String) : Screen
    /** [consoleVm] is set for a QEMU VM's console, which then offers keys sent through the API. */
    data class Web(
        val profileId: String,
        val url: String,
        val title: String,
        val isMainUi: Boolean,
        val consoleVm: ConsoleVm? = null,
    ) : Screen
}

data class ConsoleVm(val node: String, val vmid: Int)

/** Something that needs a password the app doesn't have yet. */
data class PasswordRequest(val profileId: String, val profileName: String, val then: Screen)

/** Pairing a Linux PC with a `benchyard-agent pair` code, from its edit form. */
data class PairingState(val busy: Boolean = false, val error: String? = null)

data class ServersUiState(
    val profiles: List<ServerProfile> = emptyList(),
    val backStack: List<Screen> = listOf(Screen.Home),
    val passwordRequest: PasswordRequest? = null,
    val message: String? = null,
    val pairing: PairingState = PairingState(),
    /** Profile id to whether its port answered at the last check; missing while a check runs. */
    val reachable: Map<String, Boolean> = emptyMap(),
) {
    val screen: Screen get() = backStack.last()
}

/** Saved servers, secrets and screen navigation. */
class ServersViewModel(application: Application) : AndroidViewModel(application) {
    private val profileStore = ProfileStore(application)
    private val secrets = SecretStore(application)

    /** Passwords typed this session but not remembered. Never written to disk. */
    private val sessionPasswords = mutableMapOf<String, String>()

    private val _state = MutableStateFlow(ServersUiState(profiles = profileStore.load()))
    val state: StateFlow<ServersUiState> = _state.asStateFlow()

    /** Checks every saved server's port in parallel, for the home screen's ONLINE/OFFLINE badges. */
    fun checkReachable() {
        _state.value.profiles.forEach { p ->
            viewModelScope.launch {
                val up = withContext(Dispatchers.IO) { Reachability.isReachable(p.host, p.port) }
                _state.update { it.copy(reachable = it.reachable + (p.id to up)) }
            }
        }
    }

    fun profile(id: String): ServerProfile? = _state.value.profiles.firstOrNull { it.id == id }

    fun password(profile: ServerProfile): String? =
        sessionPasswords[profile.id] ?: if (profile.rememberPassword) secrets.load(profile.id, SecretKind.PASSWORD) else null

    fun apiTokenSecret(profile: ServerProfile): String? = secrets.load(profile.id, SecretKind.API_TOKEN)

    /** The secret a Linux PC's agent knows this phone by; null until paired. */
    fun claudeDeviceSecret(profile: ServerProfile): String? = secrets.load(profile.id, SecretKind.CLAUDE_DEVICE)

    /** A client for a paired Linux PC, or null when it isn't paired (yet). */
    fun claudeClient(profile: ServerProfile): ClaudeHostClient? {
        val secret = claudeDeviceSecret(profile) ?: return null
        if (profile.deviceName.isBlank()) return null
        return ClaudeHostClient(profile.host, profile.port, profile.deviceName, secret, appVersion = BuildConfig.VERSION_NAME)
    }

    /** A client for a paired GitHub runner manager, or null when it isn't paired (yet). */
    fun managerClient(profile: ServerProfile): RunnersClient? {
        if (profile.type != ServerType.RUNNER_MANAGER || profile.deviceName.isBlank()) return null
        val secret = claudeDeviceSecret(profile) ?: return null
        return RunnersClient.signed(profile.host, profile.port, profile.deviceName, secret)
    }

    // ------------------------------------------------------------ navigation

    fun navigate(screen: Screen) = _state.update { it.copy(backStack = it.backStack + screen, pairing = PairingState()) }

    /** Returns false when already at the home screen. */
    fun back(): Boolean {
        if (_state.value.backStack.size <= 1) return false
        _state.update { it.copy(backStack = it.backStack.dropLast(1)) }
        return true
    }

    fun home() = _state.update { it.copy(backStack = listOf(Screen.Home)) }

    /** Opens the main screen for a server, asking for its password first if needed. */
    fun open(profile: ServerProfile) {
        val target = when (profile.type) {
            ServerType.IDRAC6 -> Screen.Terminal(profile.id)
            ServerType.PROXMOX -> Screen.Proxmox(profile.id)
            ServerType.LINUX_CLAUDE -> {
                // Tailscale identity plus the paired secret: no password. Unpaired: pair first.
                if (claudeClient(profile) == null) edit(profile) else navigate(Screen.ClaudeHost(profile.id))
                return
            }
            ServerType.RUNNER_MANAGER -> {
                if (managerClient(profile) == null) edit(profile) else navigate(Screen.Runners(profile.id))
                return
            }
        }
        val needsPassword = !(profile.type == ServerType.PROXMOX && profile.usesApiToken)
        openWithPassword(profile, target, needsPassword)
    }

    /**
     * A tap on a Claude alert: the PC's Control Deck first (back from anything opened below goes there), then, when the
     * alert is about [ref], what [AlertRouting] finds for it: its in-app chat, its build, or its Remote Control link in
     * the Claude app. Anything else, or any failure, leaves the deck (its Now page) showing. A tap only looks: see
     * [AlertRouting] for what it never does.
     */
    fun openAlert(profileId: String, ref: AlertRef?) {
        val p = profile(profileId) ?: return
        val deck = Screen.ClaudeHost(profileId)
        if (_state.value.screen != deck) open(p)
        val client = claudeClient(p)
        if (ref == null || client == null || _state.value.screen != deck) return
        viewModelScope.launch {
            val target = withContext(Dispatchers.IO) { AlertRouting.open(client, ref) }
            // The user went elsewhere while the PC answered: leave them there.
            if (_state.value.screen != deck) return@launch
            when (target) {
                AlertOpen.Deck -> return@launch
                is AlertOpen.Chat -> navigate(Screen.ClaudeChat(profileId, target.folder, target = ChatTarget.Chat(target.chatId)))
                is AlertOpen.Build -> navigate(Screen.Builds(profileId, target.runId))
                is AlertOpen.Link -> {
                    val view = Intent(Intent.ACTION_VIEW, Uri.parse(target.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { getApplication<Application>().startActivity(view) }.onFailure { return@launch }
                }
            }
            withContext(Dispatchers.IO) { NeedsYouNotifier(getApplication()).opened(profileId, ref.sessionId) }
        }
    }

    /** The iDRAC6 screen preview (needs the iDRAC password for its web interface). */
    fun openScreen(profile: ServerProfile) =
        openWithPassword(profile, Screen.IdracScreen(profile.id), needsPassword = true)

    /** SSH shell on the Proxmox host; [initialCommand], if given, is run once after it connects. */
    fun openShell(profile: ServerProfile, initialCommand: String? = null) =
        openWithPassword(profile, Screen.Terminal(profile.id, initialCommand), needsPassword = true)

    private fun openWithPassword(profile: ServerProfile, target: Screen, needsPassword: Boolean) {
        if (needsPassword && password(profile).isNullOrEmpty()) {
            _state.update { it.copy(passwordRequest = PasswordRequest(profile.id, profile.displayName, target)) }
        } else {
            navigate(target)
        }
    }

    fun submitPassword(password: String, remember: Boolean) {
        val request = _state.value.passwordRequest ?: return
        val profile = profile(request.profileId) ?: return
        sessionPasswords[profile.id] = password
        if (remember) {
            secrets.save(profile.id, SecretKind.PASSWORD, password)
            upsert(profile.copy(rememberPassword = true))
        }
        _state.update { it.copy(passwordRequest = null) }
        navigate(request.then)
    }

    fun cancelPasswordRequest() = _state.update { it.copy(passwordRequest = null) }

    /** Called when a login failed, so the next attempt asks again. */
    fun forgetSessionPassword(profileId: String) {
        sessionPasswords.remove(profileId)
    }

    // ------------------------------------------------------------ profiles

    fun newProfile(type: ServerType) = navigate(
        Screen.Edit(
            ServerProfile(type = type, name = "", host = "", username = if (type == ServerType.LINUX_CLAUDE || type == ServerType.RUNNER_MANAGER) "" else "root"),
            isNew = true,
        ),
    )

    fun edit(profile: ServerProfile) = navigate(Screen.Edit(profile, isNew = false))

    fun save(profile: ServerProfile, password: String, apiTokenSecret: String) {
        if (password.isNotEmpty()) sessionPasswords[profile.id] = password
        secrets.save(profile.id, SecretKind.PASSWORD, if (profile.rememberPassword) password.ifEmpty { null } else null)
        if (profile.apiTokenId.isBlank()) {
            secrets.save(profile.id, SecretKind.API_TOKEN, null)
        } else if (apiTokenSecret.isNotEmpty()) {
            secrets.save(profile.id, SecretKind.API_TOKEN, apiTokenSecret)
        }
        upsert(profile)
        back()
    }

    /**
     * Saves a Linux PC. With a pairing [code], first pairs with its agent: a fresh secret is made here, sent once,
     * and kept only if the agent accepts the code. Without one, an already paired PC's name/host/port are saved.
     */
    fun saveLinuxPc(profile: ServerProfile, code: String) {
        val pairCommand = pairCommand(profile)
        if (code.isBlank()) {
            if (claudeDeviceSecret(profile) == null) {
                _state.update { it.copy(pairing = PairingState(error = "Enter the code from `$pairCommand` on the PC.")) }
                return
            }
            upsert(profile)
            back()
            return
        }
        val deviceName = profile.deviceName.ifBlank { newDeviceName() }
        val secret = ClaudeSigner.newSecret()
        _state.update { it.copy(pairing = PairingState(busy = true)) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (profile.type == ServerType.RUNNER_MANAGER) {
                        RunnersClient.pair(profile.host, profile.port, deviceName, secret, code)
                    } else {
                        ClaudeHostClient.pair(profile.host, profile.port, deviceName, secret, code,
                            appVersion = BuildConfig.VERSION_NAME).hostname
                    }
                }
            }
            result.onSuccess { hostname ->
                secrets.save(profile.id, SecretKind.CLAUDE_DEVICE, secret)
                upsert(profile.copy(deviceName = deviceName))
                _state.update { it.copy(pairing = PairingState()) }
                back()
                showMessage("Paired with ${hostname.ifBlank { profile.host }} as $deviceName.")
            }.onFailure { e ->
                _state.update { it.copy(pairing = PairingState(error = describePairing(e, profile))) }
            }
        }
    }

    private fun pairCommand(profile: ServerProfile) =
        if (profile.type == ServerType.RUNNER_MANAGER) "gh-runner-manager pair" else "benchyard-agent pair"

    private fun describePairing(e: Throwable, profile: ServerProfile): String =
        describePairingText(e, profile).also { AppLog.shown("pairing", it, e) }

    private fun describePairingText(e: Throwable, profile: ServerProfile): String {
        val causes = generateSequence(e) { it.cause }.toList()
        val (status, code) = when (e) {
            is ClaudeApiException -> e.httpStatus to e.code
            is RunnersApiException -> e.httpStatus to e.code
            else -> 0 to ""
        }
        val installer = if (profile.type == ServerType.RUNNER_MANAGER) {
            "the runner manager set up (pve-runners/gh-runner-manager-setup.sh)"
        } else {
            "the agent installed (linux-agent/install.sh)"
        }
        return when {
            code == "bad_code" ->
                "Wrong or expired code. Run `${pairCommand(profile)}` on the PC again and enter the new code."
            code == "rate_limited" -> "Too many tries. Wait a minute, then try again."
            status == 403 ->
                "The PC refused this phone's Tailscale account. Sign in to Tailscale as the PC's owner."
            e is ClaudeApiException -> e.message ?: "The agent refused (${e.code})."
            e is RunnersApiException -> e.message ?: "The runner manager refused (${e.code})."
            causes.any { it is java.net.UnknownHostException || it is java.net.ConnectException } ->
                "Can't reach ${profile.host}:${profile.port}. Is Tailscale on (on this phone and the PC), and is " +
                    "$installer?"
            causes.any { it is java.net.SocketTimeoutException } -> "${profile.host} didn't answer in time."
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    /** E.g. `Pixel-9-a1b2`: readable in `benchyard-agent devices list`, unique enough not to replace another phone. */
    private fun newDeviceName(): String {
        val model = android.os.Build.MODEL.orEmpty().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.', '_')
            .take(50).ifBlank { "phone" }
        return "$model-${ClaudeSigner.newNonce().take(4)}"
    }

    fun delete(profile: ServerProfile) {
        secrets.deleteAll(profile.id)
        sessionPasswords.remove(profile.id)
        _state.update { s ->
            val profiles = s.profiles.filterNot { it.id == profile.id }
            profileStore.save(profiles)
            s.copy(profiles = profiles, backStack = listOf(Screen.Home))
        }
    }

    /** Moves [profile] into or out of Home's "Hidden" section; everything saved with it stays as it is. */
    fun setHidden(profile: ServerProfile, hidden: Boolean) = upsert(profile.copy(hidden = hidden))

    private fun upsert(profile: ServerProfile) = _state.update { s ->
        val existing = s.profiles.indexOfFirst { it.id == profile.id }
        val profiles = if (existing >= 0) {
            s.profiles.toMutableList().also { it[existing] = profile }
        } else {
            s.profiles + profile
        }
        profileStore.save(profiles)
        s.copy(profiles = profiles)
    }

    /** Reads a viewer.jnlp and opens a pre-filled iDRAC6 server form. */
    fun importJnlp(uri: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = input.readNBytesCompat(MAX_JNLP_BYTES + 1)
                        require(bytes.size <= MAX_JNLP_BYTES) { "File is too large to be a viewer.jnlp" }
                        bytes.toString(Charsets.UTF_8)
                    } ?: error("Could not open the file")
                }
            }
            text.onSuccess(::importJnlpText).onFailure { e -> showMessage("Could not read that file: ${e.message}") }
        }
    }

    fun importJnlpText(text: String) {
        runCatching { JnlpParser.parse(text) }
            .onSuccess { info ->
                val existing = _state.value.profiles.firstOrNull { it.type == ServerType.IDRAC6 && it.host == info.host }
                val profile = existing ?: ServerProfile.fromJnlp(info)
                _state.update { it.copy(backStack = listOf(Screen.Home)) }
                navigate(Screen.Edit(profile, isNew = existing == null))
                showMessage(
                    if (existing != null) {
                        "This iDRAC is already saved."
                    } else {
                        "Loaded ${info.host}. Enter your iDRAC password and save."
                    },
                )
            }
            .onFailure { e -> showMessage(e.message ?: "Not a valid viewer.jnlp file") }
    }

    /** Text shared to the app (not a viewer.jnlp): offered as a memory on a paired Linux PC. */
    fun shareToMemory(text: String, subject: String?) {
        if (_state.value.profiles.none { it.type == ServerType.LINUX_CLAUDE && claudeClient(it) != null }) {
            showMessage("Pair a Linux PC first; memory is saved on it.")
            return
        }
        _state.update { it.copy(backStack = listOf(Screen.Home)) }
        navigate(Screen.MemoryShare(text, subject))
    }

    fun showMessage(message: String) = _state.update { it.copy(message = message) }

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private companion object {
        const val MAX_JNLP_BYTES = 256 * 1024
    }
}
