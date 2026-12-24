package com.lilayam.dellservertools.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import org.jetbrains.skia.Image as SkiaImage

private val editableTypes = listOf(ServerType.IDRAC6, ServerType.PROXMOX)

@Composable
fun ProfilesScreen(
    services: Services,
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
    onOpen: (ServerProfile) -> Unit,
    onPreview: (String) -> Unit,
    onImport: (JnlpImport.Outcome) -> Unit = {},
    updates: com.lilayam.dellservertools.desktop.update.UpdateController? = null,
    onExit: () -> Unit = {},
    onAddLinuxPc: (() -> Unit)? = null,
    onAddRunnerManager: (() -> Unit)? = null,
    onReminders: (() -> Unit)? = null,
    onLogs: (() -> Unit)? = null,
    notice: String? = null,
    onDismissNotice: () -> Unit = {},
) {
    val profiles by services.profiles.collectAsState()
    var importError by remember { mutableStateOf<String?>(null) }
    val update = updates?.state?.collectAsState()?.value
    LaunchedEffect(updates) { updates?.checkIfDue() }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Servers", style = MaterialTheme.typography.headlineSmall)
        run {
            // Wraps onto a second line in a narrow window instead of squeezing the last button.
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                onReminders?.let { OutlinedButton(onClick = it, modifier = Modifier.testTag("open-reminders")) { Text("Reminders") } }
                onLogs?.let { OutlinedButton(onClick = it, modifier = Modifier.testTag("open-logs")) { Text("Logs") } }
                onAddLinuxPc?.let { OutlinedButton(onClick = it, modifier = Modifier.testTag("addLinuxPc")) { Text("Add Linux PC (Claude)") } }
                onAddRunnerManager?.let {
                    OutlinedButton(onClick = it, modifier = Modifier.testTag("addRunnerManager")) { Text("Add GitHub runner manager") }
                }
                OutlinedButton(
                    onClick = {
                        // Android's "Import .jnlp": Dell's viewer.jnlp only tells the app the iDRAC address and username.
                        FilePicker.pick("Import viewer.jnlp")?.let { file ->
                            JnlpImport.fromFile(file, services.profiles.value)
                                .onSuccess { importError = null; onImport(it) }
                                .onFailure { importError = it.message }
                        }
                    },
                    modifier = Modifier.testTag("import-jnlp"),
                ) { Text("Import .jnlp") }
                Button(onClick = onAdd, modifier = Modifier.testTag("addServer")) { Text("Add server") }
            }
        }
        notice?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(it, modifier = Modifier.padding(top = 10.dp).testTag("notice"))
                TextButton(onClick = onDismissNotice, modifier = Modifier.testTag("notice-ok")) { Text("OK") }
            }
        }
        importError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("importError")) }
        if (updates != null && update != null) {
            // Android keeps this in its About dialog; here it sits where the update banner appears.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("Version ${update.installedVersion}", style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("app-version"))
                TextButton(onClick = { updates.checkNow() }, enabled = !update.checking && update.progress == null,
                    modifier = Modifier.testTag("check-update")) {
                    Text(if (update.checking) "Checking..." else "Check for updates")
                }
                update.message?.let { Text(it, modifier = Modifier.testTag("update-message")) }
                update.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("updateError"))
                }
                if (update.message != null || update.error != null) {
                    TextButton(onClick = updates::clearMessage, modifier = Modifier.testTag("update-message-ok")) { Text("OK") }
                }
            }
        }
        update?.available?.let { r ->
            Card(Modifier.fillMaxWidth().testTag("updateBanner")) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Update available: ${r.displayName}", fontWeight = FontWeight.SemiBold)
                    val progress = update.progress
                    if (progress != null) {
                        if (progress >= 0f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(if (progress >= 0) "Downloading ${(progress * 100).toInt()}%" else "Downloading...",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("update-progress"))
                    } else {
                        Text("Installs quietly in the background, no admin rights needed. The app closes and opens again on " +
                            "the new version; your servers, pairings and saved passwords are kept.",
                            style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { updates?.install(onExit) }, modifier = Modifier.testTag("installUpdate")) { Text("Update") }
                            TextButton(onClick = { updates?.dismiss() }, modifier = Modifier.testTag("update-later")) { Text("Later") }
                        }
                    }
                }
            }
        }
        if (profiles.isEmpty()) Text("No servers yet. Add an iDRAC6 or a Proxmox VE host.", modifier = Modifier.testTag("emptyHint"))
        val (hidden, shown) = profiles.partition { it.hidden }
        var showHidden by remember { mutableStateOf(false) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shown + if (showHidden) hidden else emptyList(), key = { it.id }) { p ->
                Card(Modifier.fillMaxWidth().testTag("server:${p.displayName}")) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(p.displayName, style = MaterialTheme.typography.titleMedium)
                        Text("${p.type.label} - ${p.host}:${p.port}")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if ((p.type != ServerType.LINUX_CLAUDE || onAddLinuxPc != null) &&
                                (p.type != ServerType.RUNNER_MANAGER || onAddRunnerManager != null)) {
                                Button(onClick = { onOpen(p) }, modifier = Modifier.testTag("open:${p.displayName}")) {
                                    Text(if (p.type == ServerType.IDRAC6) "Terminal" else "Open")
                                }
                            }
                            if (p.type == ServerType.IDRAC6) {
                                if (ExternalLinks.isSafe(p.consoleUrl)) {
                                    OutlinedButton(onClick = { ExternalLinks.open(p.consoleUrl) }, modifier = Modifier.testTag("consolePage:${p.displayName}")) {
                                        Text("Console page")
                                    }
                                }
                                // pc-console/ runs Dell's legacy Java console on this PC (BIOS keys, F1/F2).
                                OutlinedButton(onClick = { ExternalLinks.open(ExternalLinks.PC_CONSOLE_URL) }, modifier = Modifier.testTag("javaConsole:${p.displayName}")) {
                                    Text("Java console help")
                                }
                                OutlinedButton(onClick = { onPreview(p.id) }, modifier = Modifier.testTag("preview:${p.displayName}")) {
                                    Text("Screen preview")
                                }
                            }
                            OutlinedButton(onClick = { onEdit(p.id) }, modifier = Modifier.testTag("edit:${p.displayName}")) { Text("Edit") }
                            TextButton(onClick = { services.setHidden(p.id, !p.hidden) },
                                modifier = Modifier.testTag("${if (p.hidden) "show" else "hide"}:${p.displayName}")) {
                                Text(if (p.hidden) "Show" else "Hide")
                            }
                            TextButton(onClick = { services.delete(p.id) }, modifier = Modifier.testTag("delete:${p.displayName}")) {
                                Text("Delete")
                            }
                        }
                    }
                }
            }
            if (hidden.isNotEmpty()) {
                item {
                    TextButton(onClick = { showHidden = !showHidden }, modifier = Modifier.testTag("hiddenToggle")) {
                        Text("${if (showHidden) "Collapse" else "Show"} hidden servers (${hidden.size})")
                    }
                }
            }
        }
    }
}

@Composable
fun ProfileEditScreen(services: Services, profileId: String?, onDone: () -> Unit, prefill: ServerProfile? = null, notice: String? = null) {
    val existing = remember(profileId) { profileId?.let(services::profile) }
    // A viewer.jnlp import pre-fills a new profile; fields start from it as they would from a saved one.
    val seed = existing ?: prefill
    var type by remember { mutableStateOf(seed?.type ?: ServerType.IDRAC6) }
    var name by remember { mutableStateOf(seed?.name.orEmpty()) }
    var host by remember { mutableStateOf(seed?.host.orEmpty()) }
    var username by remember { mutableStateOf(seed?.username ?: "root") }
    var port by remember { mutableStateOf((seed?.port ?: ServerProfile.defaultPort(type)).toString()) }
    var sshPort by remember { mutableStateOf((seed?.sshPort ?: 22).toString()) }
    var webPort by remember { mutableStateOf((seed?.webPort ?: 443).toString()) }
    var runnersPort by remember { mutableStateOf((seed?.runnersPort ?: ServerProfile.DEFAULT_RUNNERS_PORT).toString()) }
    var realm by remember { mutableStateOf(seed?.realm ?: "pam") }
    var tokenId by remember { mutableStateOf(seed?.apiTokenId.orEmpty()) }
    var secret by remember { mutableStateOf("") }
    var remember by remember { mutableStateOf(seed?.rememberPassword ?: false) }
    val valid = host.isNotBlank() && username.isNotBlank() && port.toIntOrNull() != null

    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (existing == null) "Add server" else "Edit server", style = MaterialTheme.typography.headlineSmall)
        notice?.let { Text(it, modifier = Modifier.testTag("editNotice")) }
        if (existing == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                editableTypes.forEach { t ->
                    FilterChip(
                        selected = type == t,
                        onClick = {
                            type = t
                            port = ServerProfile.defaultPort(t).toString()
                        },
                        label = { Text(t.label) },
                        modifier = Modifier.testTag("type:${t.name}"),
                    )
                }
            }
        }
        Field("Name", name, { name = it }, "name")
        Field("Host or IP", host, { host = it }, "host")
        Field("Username", username, { username = it }, "username")
        Field(if (type == ServerType.IDRAC6) "SSH port" else "API / web port", port, { port = it }, "port")
        if (type == ServerType.IDRAC6) Field("Web (HTTPS) port, for the screen preview", webPort, { webPort = it }, "webPort")
        if (type == ServerType.PROXMOX) {
            // Side by side: the form stays short enough to show Save without scrolling.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { Field("SSH port (shell)", sshPort, { sshPort = it }, "sshPort") }
                Box(Modifier.weight(1f)) { Field("pve-runners port", runnersPort, { runnersPort = it }, "runnersPort") }
            }
            Field("Realm (pam or pve)", realm, { realm = it }, "realm")
            Field("API token ID (optional, user@realm!name)", tokenId, { tokenId = it }, "tokenId")
        }
        OutlinedTextField(
            value = secret,
            onValueChange = { secret = it },
            label = { Text(if (type == ServerType.PROXMOX && tokenId.isNotBlank()) "API token secret" else "Password") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("field:secret"),
        )
        Row {
            Checkbox(checked = remember, onCheckedChange = { remember = it }, modifier = Modifier.testTag("rememberPassword"))
            Text("Remember (encrypted with Windows DPAPI)", modifier = Modifier.padding(top = 12.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = valid,
                modifier = Modifier.testTag("saveServer"),
                onClick = {
                    val base = existing ?: prefill ?: ServerProfile(type = type, name = name, host = host, username = username)
                    services.save(
                        base.copy(
                            name = name.trim(),
                            host = host.trim(),
                            username = username.trim(),
                            port = port.toInt(),
                            sshPort = sshPort.toIntOrNull() ?: 22,
                            webPort = webPort.toIntOrNull() ?: 443,
                            runnersPort = runnersPort.toIntOrNull() ?: ServerProfile.DEFAULT_RUNNERS_PORT,
                            realm = realm.ifBlank { "pam" },
                            apiTokenId = tokenId.trim(),
                            rememberPassword = remember,
                        ),
                        secret,
                    )
                    onDone()
                },
            ) { Text("Save") }
            OutlinedButton(onClick = onDone, modifier = Modifier.testTag("cancelEdit")) { Text("Cancel") }
        }
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit, tag: String) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("field:$tag"))
}

/** Supplies the stored secret, or asks for it, then shows [content]. */
@Composable
fun SecretGate(services: Services, profile: ServerProfile, onBack: () -> Unit, content: @Composable (String) -> Unit) {
    var secret by remember(profile.id) { mutableStateOf(services.storedSecret(profile)) }
    val current = secret
    if (current != null) {
        content(current)
        return
    }
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onBack,
        title = { Text("Password for ${profile.displayName}") },
        text = {
            OutlinedTextField(
                typed, { typed = it },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.testTag("gatePassword"),
            )
        },
        confirmButton = { TextButton(onClick = { secret = typed }, modifier = Modifier.testTag("gateOk")) { Text("Connect") } },
        dismissButton = { TextButton(onClick = onBack) { Text("Cancel") } },
    )
}

@Composable
fun FingerprintDialog(what: String, prompt: FingerprintPrompt, onTrust: () -> Unit, onReject: () -> Unit) {
    AlertDialog(
        onDismissRequest = onReject,
        title = { Text(if (prompt.changed) "$what CHANGED" else "Trust this $what?") },
        text = { Text("SHA-256 fingerprint:\n${prompt.fingerprint}", modifier = Modifier.testTag("fingerprintText")) },
        confirmButton = { TextButton(onClick = onTrust, modifier = Modifier.testTag("trustOk")) { Text("Trust") } },
        dismissButton = { TextButton(onClick = onReject, modifier = Modifier.testTag("trustCancel")) { Text("Cancel") } },
    )
}

@Composable
fun IdracPreviewScreen(services: Services, profile: ServerProfile, onBack: () -> Unit) {
    SecretGate(services, profile, onBack) { password ->
        val scope = rememberControllerScope()
        val controller = remember { IdracPreviewController(scope, services.trust) }
        val state by controller.state.collectAsState()
        // "Auto" refreshes every few seconds, as on Android (IdracPreviewController.startAuto).
        var auto by remember { mutableStateOf(true) }
        LaunchedEffect(Unit) { controller.refresh(profile, password) }
        androidx.compose.runtime.DisposableEffect(auto) {
            if (auto) controller.startAuto(profile, password)
            onDispose { controller.stopAuto() }
        }
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
                Button(onClick = { controller.refresh(profile, password) }, enabled = !state.loading, modifier = Modifier.testTag("refreshPreview")) {
                    Text(if (state.loading) "Loading..." else "Refresh")
                }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(auto, { auto = it }, Modifier.testTag("autoRefresh"))
                    Text("Auto")
                }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("previewError")) }
            state.image?.let { bytes ->
                val bitmap = remember(bytes) { SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap() }
                Image(bitmap, "Server screen", Modifier.fillMaxWidth().testTag("previewImage"))
            }
            state.certPrompt?.let {
                FingerprintDialog("iDRAC certificate", it, { controller.trustCertificate(profile, password) }, controller::rejectCertificate)
            }
        }
    }
}

@Composable
fun ProxmoxScreen(services: Services, profile: ServerProfile, onBack: () -> Unit, onShell: (String?) -> Unit, onRunners: (() -> Unit)? = null) {
    SecretGate(services, profile, onBack) { secret ->
        val scope = rememberControllerScope()
        val controller = remember { ProxmoxController(scope, services.trust) }
        val state by controller.state.collectAsState()
        LaunchedEffect(Unit) { controller.connect(profile, secret) }
        val tools = com.lilayam.dellservertools.desktop.node.rememberToolStack()
        val workbench = remember {
            com.lilayam.dellservertools.desktop.node.NodeWorkbench(scope, { controller.connectedClient }, { controller.state.value.resources }, controller::refresh,
                reconnectWithCertificate = { controller.reconnectWithCertificate(it) })
        }
        var guestRoute by remember { mutableStateOf<com.lilayam.dellservertools.desktop.guests.GuestRoute?>(null) }
        val route = guestRoute
        val client = controller.connectedClient
        if (tools.current != null) {
            // Tools opened from a guest's detail (or the storage "Restore...") sit over the guest screens; "back" returns to them.
            com.lilayam.dellservertools.desktop.node.NodeToolsHost(
                workbench, tools, onSshCommand = { onShell(it) },
                onRestore = { node, volid ->
                    tools.close()
                    guestRoute = com.lilayam.dellservertools.desktop.guests.GuestRoute.Restore(node, volid = volid)
                },
            )
            return@SecretGate
        }
        if (route != null && client != null) {
            com.lilayam.dellservertools.desktop.guests.GuestsHost(
                client, route, onExit = { guestRoute = null }, openShell = { onShell(it) }, openTool = tools::open,
                onResourcesChanged = controller::refresh,
            )
            return@SecretGate
        }
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
                OutlinedButton(onClick = controller::refresh, modifier = Modifier.testTag("refreshProxmox")) { Text("Refresh") }
                state.nodes.firstOrNull()?.let { n ->
                    OutlinedButton(onClick = { guestRoute = com.lilayam.dellservertools.desktop.guests.GuestRoute.CreateCt(n.name) }, modifier = Modifier.testTag("newCt")) { Text("New CT") }
                    OutlinedButton(onClick = { guestRoute = com.lilayam.dellservertools.desktop.guests.GuestRoute.CreateVm(n.name) }, modifier = Modifier.testTag("newVm")) { Text("New VM") }
                    OutlinedButton(onClick = { guestRoute = com.lilayam.dellservertools.desktop.guests.GuestRoute.Restore(n.name) }, modifier = Modifier.testTag("restoreBackup")) { Text("Restore") }
                }
                OutlinedButton(onClick = { onShell(null) }, modifier = Modifier.testTag("hostShell")) { Text("Host shell") }
                onRunners?.let { OutlinedButton(onClick = it, modifier = Modifier.testTag("openRunners")) { Text("Runners") } }
            }
            Text(
                state.version?.let { "Proxmox VE $it" } ?: if (state.loading) "Connecting..." else "Not connected",
                modifier = Modifier.testTag("pveVersion"),
            )
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("pveError")) }
            state.message?.let { Text(it, modifier = Modifier.testTag("pveMessage")) }
            if (state.version != null) com.lilayam.dellservertools.desktop.node.NodeToolsBar(tools, state.nodes.map { it.name })
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(state.nodes, key = { it.id }) { n ->
                    Card(Modifier.fillMaxWidth().testTag("node:${n.name}")) { Text("Node ${n.name} (${n.status})", Modifier.padding(12.dp)) }
                }
                items(state.guests, key = { it.id }) { g ->
                    Card(Modifier.fillMaxWidth().testTag("guest:${g.vmid}")) {
                        Column(Modifier.padding(12.dp)) {
                            Text("${g.guestType?.label} ${g.vmid} ${g.name} on ${g.node}: ${g.status}")
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                g.guestType?.let { type ->
                                    OutlinedButton(
                                        onClick = {
                                            guestRoute = com.lilayam.dellservertools.desktop.guests.GuestRoute.Guest(g.node, type, g.vmid ?: 0, g.name.orEmpty())
                                        },
                                        modifier = Modifier.testTag("details:${g.vmid}"),
                                    ) { Text("Details") }
                                }
                                if (g.isRunning) {
                                    GuestButton(g, "shutdown", controller)
                                    GuestButton(g, "reboot", controller)
                                    GuestButton(g, "stop", controller)
                                } else {
                                    GuestButton(g, "start", controller)
                                }
                            }
                        }
                    }
                }
                // Android lists the storages after the guests; each opens the storage screen (volumes, upload, prune...).
                items(state.resources.filter { it.type == "storage" }, key = { it.id }) { st ->
                    val name = st.storage ?: st.name
                    Card(Modifier.fillMaxWidth().testTag("storage-$name")) {
                        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Storage $name on ${st.node}: ${st.status}", Modifier.weight(1f))
                            OutlinedButton(
                                onClick = { tools.open(com.lilayam.dellservertools.desktop.node.PveTool.Storage(st.node, name)) },
                                modifier = Modifier.testTag("open-storage:$name"),
                            ) { Text("Open") }
                        }
                    }
                }
            }
            state.certPrompt?.let {
                FingerprintDialog("Proxmox certificate", it, { controller.trustCertificate(profile, secret) }, controller::rejectCertificate)
            }
        }
    }
}

@Composable
private fun GuestButton(guest: com.lilayam.dellservertools.core.proxmox.ClusterResource, action: String, controller: ProxmoxController) {
    OutlinedButton(onClick = { controller.guestAction(guest, action) }, modifier = Modifier.testTag("$action:${guest.vmid}")) {
        Text(action.replaceFirstChar(Char::uppercase))
    }
}

/**
 * A scope on real background threads for a screen's controller. Not rememberCoroutineScope: the terminal's refresh
 * loop would otherwise run on the UI clock, which in UI tests never goes idle.
 */
@Composable
fun rememberControllerScope(): kotlinx.coroutines.CoroutineScope {
    val scope = remember { kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default) }
    androidx.compose.runtime.DisposableEffect(scope) { onDispose { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() } }
    return scope
}
