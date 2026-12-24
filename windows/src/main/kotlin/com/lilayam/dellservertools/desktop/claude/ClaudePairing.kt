package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeHostInfo
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.proxmox.RunnersApiException
import com.lilayam.dellservertools.core.proxmox.RunnersClient
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope
import com.lilayam.dellservertools.desktop.storage.SecretKind
import com.lilayam.dellservertools.desktop.update.BuildInfo
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * A Linux PC's pairing: the device secret lives only in the [com.lilayam.dellservertools.desktop.storage.SecretStore]
 * (DPAPI on Windows) as [SecretKind.CLAUDE_DEVICE], is never logged, and is never part of the profile.
 */
object ClaudeAccess {
    /** The paired secret, or null when unpaired (or the stored value is unreadable or malformed). */
    fun secret(services: Services, profile: ServerProfile): String? =
        services.secrets.load(profile.id, SecretKind.CLAUDE_DEVICE)?.takeIf(ClaudeSigner::isValidSecret)

    fun isPaired(services: Services, profile: ServerProfile): Boolean =
        profile.deviceName.isNotBlank() && secret(services, profile) != null

    /** A signing client for a paired PC, or null when it isn't paired (yet). */
    fun client(services: Services, profile: ServerProfile): ClaudeHostClient? {
        if (profile.type != ServerType.LINUX_CLAUDE || profile.deviceName.isBlank()) return null
        val secret = secret(services, profile) ?: return null
        return ClaudeHostClient(profile.host, profile.port, profile.deviceName, secret, appVersion = BuildInfo.version)
    }

    /** A signing client for a paired GitHub runner manager, or null when it isn't paired (yet). */
    fun managerClient(services: Services, profile: ServerProfile): RunnersClient? {
        if (profile.type != ServerType.RUNNER_MANAGER || profile.deviceName.isBlank()) return null
        val secret = secret(services, profile) ?: return null
        return RunnersClient.signed(profile.host, profile.port, profile.deviceName, secret)
    }

    fun pairCommand(type: ServerType) = if (type == ServerType.RUNNER_MANAGER) "gh-runner-manager pair" else "benchyard-agent pair"

    /** E.g. `WORKSTATION-a1b2`: readable in `benchyard-agent devices list`, unique enough not to replace another device. */
    fun newDeviceName(computerName: String = localComputerName()): String {
        val base = computerName.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.', '_').take(50).ifBlank { "windows" }
        return "$base-${ClaudeSigner.newNonce().take(4)}"
    }

    private fun localComputerName(): String = System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
        ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull().orEmpty()
}

data class PairingState(val busy: Boolean = false, val error: String? = null)

/**
 * Saves a Linux PC or a GitHub runner manager, pairing it first when a `benchyard-agent pair` / `gh-runner-manager pair`
 * code is given (ServersViewModel.saveLinuxPc).
 */
class ClaudePairingController(
    private val scope: CoroutineScope,
    private val services: Services,
    private val pair: (host: String, port: Int, deviceName: String, secret: String, code: String) -> ClaudeHostInfo =
        { h, p, d, s, c -> ClaudeHostClient.pair(h, p, d, s, c, appVersion = BuildInfo.version) },
    /** Pairs with a runner manager; answers its host ID. */
    private val pairManager: (host: String, port: Int, deviceName: String, secret: String, code: String) -> String =
        { h, p, d, s, c -> RunnersClient.pair(h, p, d, s, c) },
    private val deviceName: () -> String = { ClaudeAccess.newDeviceName() },
) {
    private val _state = MutableStateFlow(PairingState())
    val state: StateFlow<PairingState> = _state.asStateFlow()

    /**
     * With a [code], a fresh secret is made here, sent once, and stored only if the agent accepts the code (a failed
     * re-pair keeps the old pairing). Without one, an already paired PC's name/host/port are saved.
     * [onDone] gets a message to show.
     */
    fun save(profile: ServerProfile, code: String, onDone: (String?) -> Unit) {
        if (code.isBlank()) {
            if (!ClaudeAccess.isPaired(services, profile)) {
                _state.value = PairingState(error = "Enter the code from `${ClaudeAccess.pairCommand(profile.type)}` on the PC.")
                return
            }
            services.save(profile, null)
            onDone(null)
            return
        }
        if (_state.value.busy) return
        val name = profile.deviceName.ifBlank { deviceName() }
        val secret = ClaudeSigner.newSecret()
        _state.value = PairingState(busy = true)
        scope.launch(Dispatchers.IO) {
            runCatching {
                if (profile.type == ServerType.RUNNER_MANAGER) pairManager(profile.host, profile.port, name, secret, code.trim())
                else pair(profile.host, profile.port, name, secret, code.trim()).hostname
            }
                .onSuccess { hostname ->
                    services.secrets.save(profile.id, SecretKind.CLAUDE_DEVICE, secret)
                    services.save(profile.copy(deviceName = name), null)
                    _state.value = PairingState()
                    onDone("Paired with ${hostname.ifBlank { profile.host }} as $name.")
                }
                .onFailure { e ->
                    _state.value = PairingState(error = describePairing(e, profile).also { com.lilayam.dellservertools.core.logs.AppLog.shown("pairing", it, e) })
                }
        }
    }

    private fun describePairing(e: Throwable, profile: ServerProfile): String {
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
                "Wrong or expired code. Run `${ClaudeAccess.pairCommand(profile.type)}` on the PC again and enter the new code."
            code == "rate_limited" -> "Too many tries. Wait a minute, then try again."
            status == 403 ->
                "The PC refused this computer's Tailscale account. Sign in to Tailscale as the PC's owner."
            e is ClaudeApiException -> e.message ?: "The agent refused (${e.code})."
            e is RunnersApiException -> e.message ?: "The runner manager refused (${e.code})."
            causes.any { it is UnknownHostException || it is ConnectException } ->
                "Can't reach ${profile.host}:${profile.port}. Is Tailscale on (here and on the PC), and is $installer?"
            causes.any { it is SocketTimeoutException } -> "${profile.host} didn't answer in time."
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}

/**
 * A Linux PC running the Benchyard Agent: name, Tailscale host and port, and the one-time pairing code. No username or
 * password: the agent trusts the PC owner's Tailscale identity plus the secret made when pairing.
 */
@Composable
fun LinuxPcEditScreen(
    services: Services,
    profileId: String?,
    type: ServerType = ServerType.LINUX_CLAUDE,
    onDone: (message: String?) -> Unit,
) {
    val original = remember(profileId) {
        profileId?.let(services::profile) ?: ServerProfile(type = type, name = "", host = "", username = "")
    }
    val manager = original.type == ServerType.RUNNER_MANAGER
    val pairCommand = ClaudeAccess.pairCommand(original.type)
    val scope = rememberControllerScope()
    val controller = remember { ClaudePairingController(scope, services) }
    val pairing by controller.state.collectAsState()
    val paired = profileId != null && ClaudeAccess.isPaired(services, original)
    var name by remember { mutableStateOf(original.name) }
    var host by remember { mutableStateOf(original.host) }
    var port by remember { mutableStateOf(original.port.toString()) }
    var code by remember { mutableStateOf("") }
    val portValue = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val codeValid = code.isEmpty() || code.length == 6
    val valid = host.isNotBlank() && portValue != null && codeValid && (paired || code.length == 6) && !pairing.busy

    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            if (profileId != null) "Edit ${original.displayName}"
            else if (manager) "Add GitHub runner manager" else "Add Linux PC (Claude)",
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            if (manager) {
                "Ephemeral GitHub Actions runners for your private repositories on a Linux PC, like the Proxmox runners, " +
                    "over Tailscale. Set the PC up once with gh-runner-manager-setup.sh (pve-runners/ in this app's " +
                    "repository), then run `gh-runner-manager pair` there and enter the code it prints."
            } else {
                "Manages Claude Code Remote Control and in-app chats on a Linux PC running the Benchyard Agent " +
                    "(linux-agent/ in this app's repository), over Tailscale. On the PC, run `benchyard-agent pair` and enter " +
                    "the code it prints."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("field:name"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(host, { host = it.trim() }, label = { Text("Tailscale name") }, singleLine = true,
                modifier = Modifier.weight(1f).testTag("field:host"))
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                isError = portValue == null, modifier = Modifier.width(120.dp).testTag("field:port"))
        }
        OutlinedTextField(
            code, { code = it.filter(Char::isDigit).take(6) },
            label = { Text(if (paired) "Pairing code (only to pair again)" else "Pairing code") },
            supportingText = {
                Text(if (paired) "Paired as ${original.deviceName}. Leave empty to keep it."
                else "From `$pairCommand` on the PC; works once, for 5 minutes.")
            },
            isError = !codeValid,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().testTag("field:pairCode"),
        )
        pairing.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("pairError")) }
        if (pairing.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    controller.save(original.copy(name = name.trim(), host = host, port = portValue ?: original.port, username = ""), code, onDone)
                },
                enabled = valid,
                modifier = Modifier.testTag("savePc"),
            ) { Text(if (code.isNotEmpty()) "Pair and save" else "Save") }
            OutlinedButton(onClick = { onDone(null) }, modifier = Modifier.testTag("cancelEdit")) { Text("Cancel") }
        }
        if (profileId != null) {
            Text(
                "Deleting the PC here removes this computer's pairing secret. To revoke it on the PC too, run " +
                    "`${if (manager) "gh-runner-manager" else "benchyard-agent"} devices revoke ${original.deviceName.ifBlank { "NAME" }}` there.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
