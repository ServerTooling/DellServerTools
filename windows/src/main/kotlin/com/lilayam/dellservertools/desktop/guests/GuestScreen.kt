package com.lilayam.dellservertools.desktop.guests

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.proxmox.Format
import com.lilayam.dellservertools.core.proxmox.GuestEdit
import com.lilayam.dellservertools.core.proxmox.GuestNetwork
import com.lilayam.dellservertools.core.proxmox.FirewallScope
import com.lilayam.dellservertools.core.proxmox.GuestShell
import com.lilayam.dellservertools.desktop.node.PveTool
import com.lilayam.dellservertools.core.proxmox.GuestType
import com.lilayam.dellservertools.core.proxmox.MoveDiskRequest
import com.lilayam.dellservertools.desktop.rememberControllerScope
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Green = Color(0xFF2E7D32)
private val Amber = Color(0xFFF9A825)
private val Grey = Color(0xFF757575)
private val Red = Color(0xFFC62828)

private fun statusColor(status: String): Color = when (status) {
    "running", "online", "available", "OK" -> Green
    "paused", "suspended", "prelaunch" -> Amber
    "stopped" -> Grey
    "offline", "unknown" -> Red
    else -> Grey
}

@Composable
private fun UsageLine(label: String, fraction: Double, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(40.dp))
        LinearProgressIndicator(progress = { fraction.coerceIn(0.0, 1.0).toFloat() }, modifier = Modifier.weight(1f).testTag("usage-$label"))
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

private fun LazyListScope.section(title: String) {
    item { SectionLabel(title) }
}

/**
 * Re-reads the open guest every [intervalMs]. The loop runs on real threads, not in a LaunchedEffect: a `delay`
 * loop on the composition clock keeps Compose UI tests from ever going idle.
 */
@Composable
internal fun AutoRefresh(intervalMs: Long, refresh: () -> Unit) {
    val current by rememberUpdatedState(refresh)
    val scope = rememberControllerScope()
    DisposableEffect(intervalMs) {
        val job = scope.launch {
            while (true) {
                delay(intervalMs)
                current()
            }
        }
        onDispose { job.cancel() }
    }
}

@Composable
private fun KeyValue(key: String, value: String) {
    if (value.isBlank()) return
    Row {
        Text(key, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(80.dp))
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

// ---------------------------------------------------------------- guest

/**
 * The guest's IP addresses, tap to copy: what the running guest reports, else the static ones from its
 * config. A DHCP guest only shows one while running (a VM also needs the QEMU guest agent).
 */
@Composable
private fun GuestAddresses(detail: GuestDetail, vms: GuestEnv) {
    val clipboard = LocalClipboardManager.current
    val live = detail.addresses
    val shown = live.ifEmpty { GuestNetwork.staticAddresses(detail.config) }
    shown.forEachIndexed { i, a ->
        Row(
            Modifier.fillMaxWidth().testTag("guest-ip").clickable {
                clipboard.setText(AnnotatedString(a.address))
                vms.message = "Copied ${a.address}"
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (i == 0) "IP" else "", style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(80.dp))
            Text(a.address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            Text(
                "  ${a.iface}${if (live.isEmpty()) " · static" else ""}",
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
    val running = detail.status?.isRunning == true
    if (shown.isEmpty() && running && detail.type == GuestType.QEMU && !GuestNetwork.agentEnabled(detail.config)) {
        KeyValue("IP", "Turn on the QEMU guest agent (Options) to see it.")
    }
}

private data class GuestAction(val action: String, val label: String, val confirm: String?)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GuestScreen(screen: GuestRoute.Guest, vms: GuestEnv) {
    val vm = vms.proxmox
    val state by vm.state.collectAsState()
    LaunchedEffect(screen.vmid) { vm.loadGuest(screen.node, screen.type, screen.vmid) }
    AutoRefresh(4_000) { vm.loadGuest(screen.node, screen.type, screen.vmid, full = false) }
    ForwardMessages(state.message, vms) { vm.clearMessage() }

    val detail = state.guest?.takeIf { it.vmid == screen.vmid && it.node == screen.node }
    val status = detail?.status
    val kind = screen.type.label
    var confirm by remember { mutableStateOf<GuestAction?>(null) }
    var snapshotDialog by remember { mutableStateOf(false) }
    var backupDialog by remember { mutableStateOf(false) }
    var snapshotConfirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    var unlockConfirm by remember { mutableStateOf(false) }
    var showDelete by remember { mutableStateOf(false) }
    var moveDisk by remember { mutableStateOf(false) }
    var moveTargets by remember { mutableStateOf<Result<List<String>>?>(null) }
    val scope = rememberControllerScope()
    var convertTemplate by remember { mutableStateOf(false) }
    val config = detail?.config.orEmpty().toMap()
    val isTemplate = config["template"] == "1"
    // A clone or backup holds the lock; Proxmox would refuse every action with "can't lock file ... got timeout".
    val locked = status?.actionsLocked == true
    val idle = state.busy == null && !locked

    val actions = buildList {
        if (status == null || isTemplate) return@buildList
        if (!status.isRunning) {
            add(GuestAction("start", "Start", null))
        } else {
            if (status.isPaused) {
                add(GuestAction("resume", "Resume", null))
            } else {
                add(GuestAction("shutdown", "Shut down", "Ask the guest OS to shut down cleanly."))
                add(GuestAction("reboot", "Reboot", "Ask the guest OS to reboot."))
                if (screen.type == GuestType.QEMU) {
                    add(GuestAction("suspend", "Pause", "Freeze the VM in memory."))
                    add(GuestAction("hibernate", "Hibernate", "Save the VM's memory to disk and stop it. Start resumes it."))
                }
            }
            add(GuestAction("stop", "Stop", "Pull the plug immediately. Unsaved data in the guest is lost."))
            if (screen.type == GuestType.QEMU) {
                add(GuestAction("reset", "Reset", "Hard-reset the VM, like pressing its reset button."))
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text("${screen.vmid} · ${status?.name?.ifBlank { null } ?: screen.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("$kind on ${screen.node}", style = MaterialTheme.typography.labelSmall)
                }
            },
            navigationIcon = { IconButton(onClick = { vms.servers.back() }, modifier = Modifier.testTag("back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                IconButton(onClick = {
                    vms.servers.navigate(GuestRoute.EditGuest(screen.node, screen.type, screen.vmid, screen.name))
                }, modifier = Modifier.testTag("guest-edit")) { Icon(Icons.Filled.Edit, "Edit") }
                IconButton(onClick = {
                    vms.servers.navigate(GuestRoute.CloneGuest(screen.node, screen.type, screen.vmid, screen.name))
                }, modifier = Modifier.testTag("guest-clone")) { Icon(Icons.Filled.ContentCopy, "Clone") }
                IconButton(onClick = { showDelete = true }, enabled = idle, modifier = Modifier.testTag("guest-delete")) {
                    Icon(Icons.Filled.Delete, "Delete", tint = MaterialTheme.colorScheme.error)
                }
            },
        )
        BusyBar(state.busy, onStop = state.busyTask?.let { (n, upid) -> { vm.stopTask(n, upid) } })
        LazyColumn(
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (status == null) {
                            Text(state.error ?: "Loading…")
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val shown = if (status.isPaused) "paused" else status.status
                                StatusDot(statusColor(shown))
                                Spacer(Modifier.width(8.dp))
                                Text(shown.replaceFirstChar { it.uppercase() }, fontWeight = FontWeight.SemiBold)
                                status.lock?.let { Text("  · locked ($it)", style = MaterialTheme.typography.labelSmall) }
                                if (isTemplate) Text("  · template", style = MaterialTheme.typography.labelSmall)
                            }
                            if (locked) {
                                Text(
                                    "A ${status.lock} task holds this $kind. Start and changes come back when it finishes. " +
                                        "If it was cut off (a reboot or restart), the lock stays until you unlock it.",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.testTag("guest-locked"),
                                )
                                OutlinedButton(onClick = { unlockConfirm = true }, modifier = Modifier.testTag("guest-unlock")) {
                                    Text("Unlock…")
                                }
                            }
                            if (status.isRunning) {
                                UsageLine("CPU", status.cpu, "${Format.percent(status.cpu)} of ${status.cpus}")
                                if (status.maxMem > 0) {
                                    UsageLine(
                                        "RAM",
                                        status.mem.toDouble() / status.maxMem,
                                        "${Format.bytes(status.mem)} / ${Format.bytes(status.maxMem)}",
                                    )
                                }
                                KeyValue("Uptime", Format.duration(status.uptime))
                            }
                            if (status.maxDisk > 0) KeyValue("Disk", Format.bytes(status.maxDisk))
                            detail?.let { GuestAddresses(it, vms) }
                            if (detail?.config?.isNotEmpty() == true) {
                                // Protection blocks deleting the guest and its disks, as in the web UI's Options tab.
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Protection (can't be deleted)", modifier = Modifier.weight(1f))
                                    Switch(
                                        checked = config["protection"] == "1",
                                        onCheckedChange = { on ->
                                            val edit = GuestEdit(screen.type, config).with("protection", if (on) "1" else "")
                                            vm.editGuest(screen.node, screen.type, screen.vmid, edit) {}
                                        },
                                        enabled = idle,
                                        modifier = Modifier.testTag("guest-protection"),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    actions.forEach { action ->
                        val destructive = action.action in setOf("stop", "reset")
                        if (action.confirm == null) {
                            FilledTonalButton(
                                onClick = { vm.guestAction(screen.node, screen.type, screen.vmid, action.action, "${action.label} $kind ${screen.vmid}") },
                                enabled = idle,
                                modifier = Modifier.testTag("guest-action-${action.action}"),
                            ) { Text(action.label) }
                        } else {
                            OutlinedButton(onClick = { confirm = action }, enabled = idle, modifier = Modifier.testTag("guest-action-${action.action}")) {
                                Text(action.label, color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified)
                            }
                        }
                    }
                    // Shell runs `pct enter` in the SSH terminal, as on Android; Console is termproxy (CT) or VNC (VM).
                    vms.openShell?.let { openShell ->
                        GuestShell.enterCommand(screen.type, screen.vmid)?.let { shellCommand ->
                            FilledTonalButton(
                                onClick = { openShell(shellCommand) },
                                enabled = status?.isRunning == true,
                                modifier = Modifier.testTag("guest-shell"),
                            ) { Text("Shell") }
                        }
                    }
                    vms.openTool?.let { openTool ->
                        FilledTonalButton(
                            onClick = {
                                openTool(
                                    when (screen.type) {
                                        GuestType.QEMU -> PveTool.Vnc(screen.node, screen.vmid, screen.name)
                                        GuestType.LXC -> PveTool.Shell(screen.node, screen.vmid, "Console ${screen.vmid}")
                                    },
                                )
                            },
                            enabled = status?.isRunning == true,
                            modifier = Modifier.testTag("guest-console"),
                        ) { Text("Console") }
                    }
                    OutlinedButton(onClick = { backupDialog = true }, enabled = idle, modifier = Modifier.testTag("guest-backup")) { Text("Back up now") }
                    if (detail?.config?.isNotEmpty() == true && MoveDiskRequest.movable(GuestEdit(screen.type, config)).isNotEmpty()) {
                        OutlinedButton(
                            onClick = {
                                moveDisk = true
                                moveTargets = null
                                // Loaded from the tap, not from a LaunchedEffect in the dialog: under Robolectric that effect's result never
                                // reached the dialog, while a scope launched from a click does (as in the download dialog).
                                val content = if (screen.type == GuestType.QEMU) "images" else "rootdir"
                                scope.launch {
                                    moveTargets = vm.fetch { c -> c.storage(screen.node).filter { it.active && it.holds(content) }.map { it.storage } }
                                }
                            },
                            enabled = idle,
                            modifier = Modifier.testTag("guest-move-disk"),
                        ) { Text(if (screen.type == GuestType.QEMU) "Move disk" else "Move volume") }
                    }
                    if (status != null && !status.isRunning && !isTemplate && detail?.config?.isNotEmpty() == true) {
                        OutlinedButton(
                            onClick = { convertTemplate = true },
                            enabled = idle,
                            modifier = Modifier.testTag("guest-template"),
                        ) { Text("Convert to template") }
                    }
                    OutlinedButton(
                        onClick = { vms.servers.navigate(GuestRoute.Restore(screen.node, screen.vmid)) },
                        enabled = !locked,
                        modifier = Modifier.testTag("guest-restore"),
                    ) { Text("Restore") }
                    vms.openTool?.let { openTool ->
                        OutlinedButton(
                            onClick = { openTool(PveTool.Firewall(FirewallScope(screen.node, screen.type, screen.vmid))) },
                            modifier = Modifier.testTag("guest-firewall"),
                        ) { Text("Firewall") }
                        OutlinedButton(
                            onClick = { openTool(PveTool.Graphs(screen.node, "$kind ${screen.vmid} graphs", screen.type, screen.vmid)) },
                            modifier = Modifier.testTag("guest-graphs"),
                        ) { Text("Graphs") }
                    }
                }
            }

            section("Snapshots")
            val snapshots = detail?.snapshots.orEmpty().filterNot { it.isCurrent }
            if (snapshots.isEmpty()) {
                item { Text("No snapshots.", style = MaterialTheme.typography.bodySmall) }
            }
            items(snapshots, key = { "snap-${it.name}" }) { snap ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(snap.name, fontWeight = FontWeight.SemiBold)
                        snap.time?.let { Text(formatTime(it), style = MaterialTheme.typography.labelSmall) }
                        if (snap.description.isNotBlank()) Text(snap.description, style = MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton(onClick = { snapshotConfirm = "rollback" to snap.name }, enabled = idle, modifier = Modifier.testTag("snapshot-rollback:${snap.name}")) {
                                Text("Roll back")
                            }
                            TextButton(onClick = { snapshotConfirm = "delete" to snap.name }, enabled = idle, modifier = Modifier.testTag("snapshot-delete:${snap.name}")) {
                                Text("Delete", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
            item {
                OutlinedButton(onClick = { snapshotDialog = true }, enabled = idle && detail != null, modifier = Modifier.testTag("snapshot-take")) {
                    Text("Take snapshot")
                }
            }

            if (detail?.config?.isNotEmpty() == true) {
                section("Configuration")
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(12.dp).horizontalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            detail.config.forEach { (key, value) ->
                                Row {
                                    Text(key, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.width(110.dp))
                                    Text(value, fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = false)
                                }
                            }
                        }
                    }
                }
                item {
                    Text(
                        "To change hardware or options, tap Edit (pencil) at the top.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }

    confirm?.let { action ->
        ConfirmDialog(
            title = "${action.label} $kind ${screen.vmid}?",
            text = action.confirm.orEmpty(),
            confirmLabel = action.label,
            onConfirm = {
                if (action.action == "hibernate") {
                    vm.hibernate(screen.node, screen.vmid)
                } else {
                    vm.guestAction(screen.node, screen.type, screen.vmid, action.action, "${action.label} $kind ${screen.vmid}")
                }
            },
            onDismiss = { confirm = null },
        )
    }
    if (unlockConfirm) {
        val command = GuestShell.unlockCommand(screen.type, screen.vmid)
        ConfirmDialog(
            title = "Unlock $kind ${screen.vmid}?",
            text = "Only if no ${status?.lock ?: ""} task is still running for it (check Tasks): a lock left by a task " +
                "that was cut off, e.g. by a reboot, stays until it is cleared. This opens the host shell and runs " +
                "\"$command\".",
            confirmLabel = "Unlock",
            onConfirm = {
                vms.openShell?.invoke(command)
                    ?: run { vms.message = "Run this on the Proxmox host shell: $command" }
            },
            onDismiss = { unlockConfirm = false },
        )
    }
    snapshotConfirm?.let { (what, name) ->
        ConfirmDialog(
            title = if (what == "rollback") "Roll back to \"$name\"?" else "Delete snapshot \"$name\"?",
            text = if (what == "rollback") {
                "The $kind goes back to the state of this snapshot. Changes made since are lost."
            } else {
                "The snapshot is removed. The current state of the $kind is not affected."
            },
            confirmLabel = if (what == "rollback") "Roll back" else "Delete",
            onConfirm = {
                if (what == "rollback") {
                    vm.rollbackSnapshot(screen.node, screen.type, screen.vmid, name)
                } else {
                    vm.deleteSnapshot(screen.node, screen.type, screen.vmid, name)
                }
            },
            onDismiss = { snapshotConfirm = null },
        )
    }
    if (snapshotDialog) {
        SnapshotDialog(
            canSaveRam = screen.type == GuestType.QEMU && status?.isRunning == true,
            onCreate = { name, description, withRam ->
                vm.createSnapshot(screen.node, screen.type, screen.vmid, name, description, withRam)
            },
            onDismiss = { snapshotDialog = false },
        )
    }
    if (backupDialog) {
        val storages = state.resources.filter { it.type == "storage" && it.node == screen.node }.mapNotNull { it.storage }
        BackupDialog(
            storages = storages,
            onBackup = { storage -> vm.backup(screen.node, screen.type, screen.vmid, storage) },
            onDismiss = { backupDialog = false },
        )
    }
    if (moveDisk) {
        MoveDiskDialog(screen.node, screen.type, screen.vmid, config, status?.isRunning == true, moveTargets, vms) { moveDisk = false }
    }
    if (convertTemplate) {
        TypedConfirmDialog(
            title = "Convert $kind ${screen.vmid} to a template?",
            text = "A template can't be started or turned back into a normal $kind. Its disks become read-only bases " +
                "for clones.",
            expected = screen.vmid.toString(),
            confirmLabel = "Convert",
            tag = "template",
            onConfirm = { vm.convertToTemplate(screen.node, screen.type, screen.vmid) },
            onDismiss = { convertTemplate = false },
        )
    }
    if (showDelete) {
        DeleteGuestDialog(
            kind = kind,
            vmid = screen.vmid,
            name = status?.name?.ifBlank { null } ?: screen.name,
            running = status?.isRunning == true,
            onDelete = { purge -> vm.deleteGuest(screen.node, screen.type, screen.vmid, purge) { vms.servers.back() } },
            onDismiss = { showDelete = false },
        )
    }
}

@Composable
private fun DeleteGuestDialog(
    kind: String,
    vmid: Int,
    name: String,
    running: Boolean,
    onDelete: (purge: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    var purge by remember { mutableStateOf(true) }
    val confirmed = typed.trim() == vmid.toString()
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete $kind $vmid?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "This permanently destroys \"$name\" and its disks. It cannot be undone.",
                    color = MaterialTheme.colorScheme.error,
                )
                if (running) {
                    Text(
                        "It is still running — stop it first, or the delete will be refused.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it.filter(Char::isDigit) },
                    label = { Text("Type the ID ($vmid) to confirm") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("delete-confirm"),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = purge, onCheckedChange = { purge = it })
                    Text("Also remove from backups and job configs (purge)", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDelete(purge)
                    onDismiss()
                },
                enabled = confirmed,
                modifier = Modifier.testTag("delete-go"),
            ) { Text("Delete", color = if (confirmed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupDialog(storages: List<String>, onBackup: (String?) -> Unit, onDismiss: () -> Unit) {
    var storage by remember { mutableStateOf("") }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Back up now") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Snapshot-mode backup (zstd). The guest keeps running.")
                Text("Target storage (must allow backups; empty = node default):", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    storages.forEach { s ->
                        FilterChip(selected = storage == s, onClick = { storage = if (storage == s) "" else s }, label = { Text(s) })
                    }
                }
                OutlinedTextField(value = storage, onValueChange = { storage = it.trim() }, label = { Text("Storage") }, singleLine = true, modifier = Modifier.testTag("backup-storage"))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onBackup(storage.ifBlank { null })
                onDismiss()
            }, modifier = Modifier.testTag("backup-go")) { Text("Start backup") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}


private fun formatTime(epochSeconds: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochSeconds * 1000))
