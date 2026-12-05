package com.lilayam.dellservertools.desktop.node

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.proxmox.DownloadUrlRequest
import com.lilayam.dellservertools.core.proxmox.Format
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import com.lilayam.dellservertools.core.proxmox.PruneEntry
import com.lilayam.dellservertools.core.proxmox.PruneOptions
import com.lilayam.dellservertools.core.proxmox.StorageFiles
import com.lilayam.dellservertools.core.proxmox.StorageForm
import com.lilayam.dellservertools.core.proxmox.StorageKind
import com.lilayam.dellservertools.core.proxmox.StorageStatus
import com.lilayam.dellservertools.core.proxmox.StorageVolume
import com.lilayam.dellservertools.core.proxmox.ZfsPool
import com.lilayam.dellservertools.desktop.FilePicker
import com.lilayam.dellservertools.desktop.rememberControllerScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Direct port of Android's StorageScreen (ProxmoxScreens.kt), StorageActions.kt (actions, upload/download dialogs,
// VolumeDialog, PruneScreen, StorageFormScreen) and ProxmoxViewModel.loadStorage.

/** What Android's ProxmoxViewModel.loadStorage keeps in StorageDetail. */
private class StorageDetailData(
    val status: StorageStatus,
    val config: List<Pair<String, String>>,
    val volumes: List<StorageVolume>,
    val zfs: ZfsPool?,
)

private fun loadStorageDetail(c: ProxmoxClient, node: String, storage: String): StorageDetailData {
    val status = c.storageStatus(node, storage)
    // The storage.cfg entry needs Datastore.Allocate, the pool status Sys.Audit: optional extras.
    val config = runCatching { c.storageConfig(storage) }.getOrDefault(emptyList())
    val volumes = if (status.active) runCatching { c.storageContent(node, storage) }.getOrDefault(emptyList()) else emptyList()
    val pool = config.firstOrNull { it.first == "pool" }?.second?.substringBefore('/')
    val zfs = if (status.type == "zfspool" && pool != null) runCatching { c.zfsPool(node, pool) }.getOrNull() else null
    return StorageDetailData(status, config, volumes, zfs)
}

private fun stoContentLabel(content: String): String = when (content) {
    "images" -> "VM disks"
    "rootdir" -> "Container volumes"
    "iso" -> "ISO images"
    "vztmpl" -> "Container templates"
    "backup" -> "Backups"
    "snippets" -> "Snippets"
    "import" -> "Import"
    else -> content
}

private fun LazyListScope.stoSection(title: String) {
    item { Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
}

@Composable
private fun StoKeyValue(key: String, value: String) {
    if (value.isBlank()) return
    Row {
        Text(key, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(80.dp))
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun StoUsageLine(label: String, fraction: Double, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(40.dp))
        LinearProgressIndicator(progress = { fraction.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.weight(1f))
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * Like AutoRefresh, but timed on a real dispatcher: a delay on the composition's own clock never lets a Compose UI
 * test go idle (waitForIdle keeps advancing the virtual time).
 */
@Composable
private fun StoAutoRefresh(enabled: Boolean, intervalMs: Long, refresh: () -> Unit) {
    LaunchedEffect(enabled) {
        withContext(Dispatchers.Default) {
            while (enabled) {
                delay(intervalMs)
                refresh()
            }
        }
    }
}

/** Shows [busy], with the upload's percentage when the running action is the upload. */
private fun busyLabel(busy: String?, uploadLabel: String?, percent: Int): String? =
    if (busy != null && uploadLabel != null && busy == uploadLabel) "$uploadLabel ($percent%)" else busy

// ---------------------------------------------------------------- storage

@Composable
fun StorageScreen(wb: NodeWorkbench, tool: PveTool.Storage, nav: ToolNav) {
    val state by wb.state.collectAsState()
    var detail by remember(tool) { mutableStateOf<StorageDetailData?>(null) }
    var error by remember(tool) { mutableStateOf<String?>(null) }
    var version by remember(tool) { mutableIntStateOf(0) }
    var uploadLabel by remember { mutableStateOf<String?>(null) }
    var uploadPercent by remember { mutableIntStateOf(0) }
    var openVolume by remember { mutableStateOf<StorageVolume?>(null) }
    val reload: () -> Unit = { version++ }
    LaunchedEffect(tool, version) {
        wb.fetch { loadStorageDetail(it, tool.node, tool.storage) }
            .onSuccess { detail = it; error = null }
            .onFailure { error = it.message }
    }
    StoAutoRefresh(wb.connected, 15_000, reload)

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ToolHeader("Storage ${tool.storage}", onBack = nav.back)
        BusyBar(busyLabel(state.busy, uploadLabel, uploadPercent))
        MessageLine(state.message, wb::clearMessage)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val d = detail
            val status = d?.status
            if (d == null || status == null) {
                item { Text(error ?: "Loading...") }
                return@LazyColumn
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (status.total > 0) {
                            StoUsageLine(
                                "Used",
                                status.used.toDouble() / status.total,
                                "${Format.bytes(status.used)} / ${Format.bytes(status.total)}",
                            )
                        }
                        StoKeyValue("Free", if (status.total > 0) Format.bytes(status.avail) else "")
                        StoKeyValue("Type", status.type)
                        StoKeyValue("Node", tool.node)
                        StoKeyValue("Content", status.content.joinToString(", ") { stoContentLabel(it) })
                        StoKeyValue("State", if (!status.enabled) "disabled" else if (status.active) "active" else "inactive")
                        StoKeyValue("Shared", if (status.shared) "yes" else "no")
                    }
                }
            }
            d.zfs?.let { zfs ->
                stoSection("ZFS pool ${zfs.name}")
                item {
                    Card(Modifier.fillMaxWidth().testTag("zfs-pool")) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                zfs.state,
                                fontWeight = FontWeight.SemiBold,
                                color = if (zfs.state == "ONLINE") Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                            )
                            StoKeyValue("Scan", zfs.scan)
                            StoKeyValue("Errors", zfs.errors)
                            StoKeyValue("Status", zfs.status)
                            StoKeyValue("Action", zfs.action)
                            HorizontalDivider()
                            Text("Device · state · read/write/cksum errors", style = MaterialTheme.typography.labelSmall)
                            zfs.devices.forEach { dev ->
                                Text(
                                    "${"  ".repeat(dev.depth)}${dev.name}  ${dev.state}  ${dev.read}/${dev.write}/${dev.cksum}" +
                                        if (dev.msg.isNotEmpty()) "  ${dev.msg}" else "",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = if (dev.state.isEmpty() || dev.state == "ONLINE") Color.Unspecified else MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
            if (d.config.isNotEmpty()) {
                stoSection("Configuration")
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            d.config.forEach { (k, v) -> StoKeyValue(k, v) }
                        }
                    }
                }
            }
            // Below the details, so the summary and configuration stay on the first screen.
            // The storage.cfg entry only loads with Datastore.Allocate, which editing needs too.
            stoSection("Actions")
            item {
                StorageActions(
                    wb, tool, status.content, editable = d.config.isNotEmpty(), nav, reload,
                    onUploadProgress = { label, percent -> uploadLabel = label; uploadPercent = percent },
                )
            }
            d.volumes.groupBy { it.content }.forEach { (content, volumes) ->
                stoSection("${stoContentLabel(content)} (${volumes.size}, ${Format.bytes(volumes.sumOf { it.size })})")
                items(volumes, key = { it.volid }) { v ->
                    Card(Modifier.fillMaxWidth().clickable { openVolume = v }.testTag("volume-${v.name}")) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    v.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(Format.bytes(v.size), style = MaterialTheme.typography.labelSmall)
                            }
                            val meta = listOfNotNull(
                                v.vmid?.let { "guest $it" },
                                v.format.takeIf { it.isNotEmpty() },
                                v.ctime?.let(::formatStorageTime),
                                "protected".takeIf { v.protected },
                            )
                            if (meta.isNotEmpty()) Text(meta.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
                            if (v.notes.isNotEmpty()) Text(v.notes, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                        }
                    }
                }
            }
        }
    }
    openVolume?.let { v -> VolumeDialog(wb, tool, v, reload, nav.restore) { openVolume = null } }
}

// ---------------------------------------------------------------- storage screen actions

/** The buttons under a storage's summary: upload, download, graphs, prune, edit, remove. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StorageActions(
    wb: NodeWorkbench,
    tool: PveTool.Storage,
    content: List<String>,
    editable: Boolean,
    nav: ToolNav,
    reload: () -> Unit,
    onUploadProgress: (label: String, percent: Int) -> Unit,
) {
    val state by wb.state.collectAsState()
    val fileContents = content.filter { it == "iso" || it == "vztmpl" }
    var picked by remember { mutableStateOf<File?>(null) }
    var download by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    val idle = state.busy == null

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fileContents.isNotEmpty()) {
            OutlinedButton(
                onClick = { FilePicker.pick("Upload to ${tool.storage}")?.let { picked = it } },
                enabled = idle,
                modifier = Modifier.testTag("storage-upload"),
            ) { Text("Upload") }
            OutlinedButton(onClick = { download = true }, enabled = idle, modifier = Modifier.testTag("storage-download")) {
                Text("Download from URL")
            }
        }
        OutlinedButton(
            onClick = { nav.open(PveTool.Graphs(tool.node, "Storage ${tool.storage} graphs", storage = tool.storage)) },
            modifier = Modifier.testTag("storage-graphs"),
        ) { Text("Graphs") }
        if ("backup" in content) {
            OutlinedButton(onClick = { nav.open(PveTool.Prune(tool.node, tool.storage)) }, modifier = Modifier.testTag("storage-prune")) {
                Text("Prune backups")
            }
        }
        if (editable) {
            OutlinedButton(onClick = { nav.open(PveTool.StorageForm(tool.node, tool.storage)) }, modifier = Modifier.testTag("storage-edit")) {
                Text("Edit")
            }
            OutlinedButton(onClick = { remove = true }, enabled = idle, modifier = Modifier.testTag("storage-remove")) {
                Text("Remove", color = MaterialTheme.colorScheme.error)
            }
        }
    }

    picked?.let { file ->
        UploadDialog(file, fileContents, onDismiss = { picked = null }) { contentType, name ->
            val label = "Upload $name"
            val size = file.length()
            onUploadProgress(label, 0)
            // Streams the file, so a multi-GB ISO never sits in memory; the busy bar shows the percentage sent.
            wb.task(label, tool.node, onDone = reload) { c ->
                file.inputStream().use { input ->
                    c.upload(tool.node, tool.storage, contentType, name, size, input) { sent ->
                        onUploadProgress(label, if (size > 0) (sent * 100 / size).toInt() else 100)
                    }
                }
            }
        }
    }
    if (download) DownloadUrlDialog(wb, tool, fileContents, reload) { download = false }
    if (remove) {
        TypedConfirmDialog(
            title = "Remove storage ${tool.storage}?",
            text = "Proxmox forgets this storage. The files and disks on it are not deleted, but guests using it " +
                "can't start until it is added again.",
            expected = tool.storage,
            confirmLabel = "Remove",
            tag = "storage-remove",
            onConfirm = { wb.change("Remove storage ${tool.storage}", onDone = nav.back) { it.deleteStorage(tool.storage) } },
            onDismiss = { remove = false },
        )
    }
}

private fun guessContent(name: String, contents: List<String>): String =
    contents.firstOrNull { c -> StorageFiles.extensions(c).any { name.lowercase().endsWith(it) } } ?: contents.first()

@Composable
private fun ContentChoice(contents: List<String>, selected: String, onSelect: (String) -> Unit) {
    if (contents.size < 2) return
    ChipRow(contents.map { it to stoContentLabel(it) }, selected, "content", onSelect)
}

@Composable
private fun UploadDialog(file: File, contents: List<String>, onDismiss: () -> Unit, onUpload: (String, String) -> Unit) {
    var content by remember { mutableStateOf(guessContent(file.name, contents)) }
    var name by remember { mutableStateOf(file.name) }
    val problem = StorageFiles.filenameError(content, name)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload ${Format.bytes(file.length())}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ContentChoice(contents, content) { content = it }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.trim() },
                    label = { Text("File name on the server") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("upload-name"),
                )
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Text("Keep the app open until the upload finishes.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onUpload(content, name)
                    onDismiss()
                },
                enabled = problem == null,
                modifier = Modifier.testTag("upload-go"),
            ) { Text("Upload") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DownloadUrlDialog(wb: NodeWorkbench, tool: PveTool.Storage, contents: List<String>, reload: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberControllerScope()
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var content by remember { mutableStateOf(contents.first()) }
    var checksum by remember { mutableStateOf("") }
    var algorithm by remember { mutableStateOf("sha256") }
    var verify by remember { mutableStateOf(true) }
    var info by remember { mutableStateOf<String?>(null) }
    val request = DownloadUrlRequest(url, name, content, checksum, algorithm, verify)
    val problem = request.validate()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download from URL") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The server downloads the file itself, straight into \"${tool.storage}\".", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        // Follow the URL's file name until the user types their own.
                        if (name.isEmpty() || name == StorageFiles.filenameFromUrl(url)) name = StorageFiles.filenameFromUrl(it.trim())
                        url = it.trim()
                        info = null
                    },
                    label = { Text("URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("download-url"),
                )
                TextButton(
                    onClick = {
                        info = "Checking..."
                        scope.launch {
                            wb.fetch { it.queryUrlMetadata(tool.node, url, verify) }
                                .onSuccess { m ->
                                    if (m.filename.isNotEmpty()) name = m.filename
                                    content = guessContent(name, contents)
                                    info = listOfNotNull(m.size?.let(Format::bytes), m.mimetype.ifEmpty { null }).joinToString(" · ")
                                        .ifEmpty { "Reachable." }
                                }
                                .onFailure { info = it.message }
                        }
                    },
                    enabled = url.startsWith("http"),
                    modifier = Modifier.testTag("download-query"),
                ) { Text("Look up name and size") }
                info?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                ContentChoice(contents, content) { content = it }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.trim() },
                    label = { Text("File name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("download-name"),
                )
                Dropdown("Checksum type", DownloadUrlRequest.ALGORITHMS.map { it to it.uppercase() }, algorithm, "download-algorithm") { algorithm = it }
                OutlinedTextField(
                    value = checksum,
                    onValueChange = { checksum = it.trim() },
                    label = { Text("Checksum (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("download-checksum"),
                )
                CheckRow("Verify the server's certificate", verify) { verify = it }
                if (url.isNotEmpty()) problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    wb.task("Download ${request.filename}", tool.node, onDone = reload) { it.downloadUrl(tool.node, tool.storage, request) }
                    onDismiss()
                },
                enabled = problem == null,
                modifier = Modifier.testTag("download-go"),
            ) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** What clicking a volume offers: restoring a backup, its notes and protection, or deleting it. */
@Composable
private fun VolumeDialog(
    wb: NodeWorkbench, tool: PveTool.Storage, volume: StorageVolume, reload: () -> Unit, onRestore: (String, String) -> Unit, onDismiss: () -> Unit,
) {
    val state by wb.state.collectAsState()
    val isBackup = volume.content == "backup"
    var notes by remember { mutableStateOf(volume.notes) }
    var protected by remember { mutableStateOf(volume.protected) }
    var confirmDelete by remember { mutableStateOf(false) }
    // As in the web UI: a guest's own disk is removed with the guest (or as an unused disk), not from here.
    val owner = wb.guests().firstOrNull { it.vmid != null && it.vmid == volume.vmid }
    val inUse = owner != null && (volume.content == "images" || volume.content == "rootdir")
    val blocked = when {
        volume.protected -> "Protected backups can't be deleted. Turn protection off first."
        inUse -> "Belongs to ${owner?.guestType?.label} ${owner?.vmid}. Remove it from the guest's hardware instead."
        else -> null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(volume.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    listOfNotNull(stoContentLabel(volume.content), Format.bytes(volume.size), volume.ctime?.let(::formatStorageTime))
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (isBackup && com.lilayam.dellservertools.core.proxmox.RestoreRequest.typeOf(volume) != null) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onRestore(tool.node, volume.volid)
                        },
                        modifier = Modifier.fillMaxWidth().testTag("volume-restore"),
                    ) { Text("Restore…") }
                }
                if (isBackup) {
                    OutlinedTextField(
                        value = notes,
                        onValueChange = { notes = it },
                        label = { Text("Notes") },
                        modifier = Modifier.fillMaxWidth().testTag("volume-notes"),
                    )
                    CheckRow("Protected (never pruned or deleted)", protected, Modifier.testTag("volume-protected")) { protected = it }
                    OutlinedButton(
                        onClick = {
                            wb.task("Update ${volume.name}", tool.node, onDone = reload) { c ->
                                c.updateVolume(tool.node, tool.storage, volume.volid, notes, protected)
                                null
                            }
                            onDismiss()
                        },
                        enabled = (notes != volume.notes || protected != volume.protected) && state.busy == null,
                        modifier = Modifier.fillMaxWidth().testTag("volume-save"),
                    ) { Text("Save notes and protection") }
                }
                blocked?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                OutlinedButton(
                    onClick = {
                        if (!confirmDelete) {
                            confirmDelete = true
                        } else {
                            wb.task("Delete ${volume.name}", tool.node, onDone = reload) { c ->
                                c.deleteVolume(tool.node, tool.storage, volume.volid)
                            }
                            onDismiss()
                        }
                    },
                    enabled = blocked == null && state.busy == null,
                    modifier = Modifier.fillMaxWidth().testTag("volume-delete"),
                ) {
                    Text(
                        if (confirmDelete) "Tap again to delete for good" else "Delete",
                        color = if (blocked == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("volume-close")) { Text("Close") } },
    )
}

/** A destructive action confirmed by typing a name or ID. */
@Composable
private fun TypedConfirmDialog(
    title: String,
    text: String,
    expected: String,
    confirmLabel: String,
    tag: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    val confirmed = typed.trim() == expected
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text, color = MaterialTheme.colorScheme.error)
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text("Type \"$expected\" to confirm") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("$tag-confirm"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm()
                    onDismiss()
                },
                enabled = confirmed,
                modifier = Modifier.testTag("$tag-go"),
            ) { Text(confirmLabel, color = if (confirmed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---------------------------------------------------------------- prune

private val PRUNE_LABELS = listOf(
    "keep-last" to "Last",
    "keep-hourly" to "Hourly",
    "keep-daily" to "Daily",
    "keep-weekly" to "Weekly",
    "keep-monthly" to "Monthly",
    "keep-yearly" to "Yearly",
)

private fun PruneOptions.withCount(key: String, n: Int?): PruneOptions = when (key) {
    "keep-last" -> copy(keepLast = n, keepAll = false)
    "keep-hourly" -> copy(keepHourly = n, keepAll = false)
    "keep-daily" -> copy(keepDaily = n, keepAll = false)
    "keep-weekly" -> copy(keepWeekly = n, keepAll = false)
    "keep-monthly" -> copy(keepMonthly = n, keepAll = false)
    "keep-yearly" -> copy(keepYearly = n, keepAll = false)
    else -> this
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PruneScreen(wb: NodeWorkbench, tool: PveTool.Prune, nav: ToolNav) {
    val state by wb.state.collectAsState()
    val scope = rememberControllerScope()

    // The fields hold text so a cleared box means "not set".
    var fields by remember { mutableStateOf<Map<String, String>?>(null) }
    var vmid by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<List<PruneEntry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }

    fun options(): PruneOptions {
        val f = fields.orEmpty()
        fun n(k: String) = f[k]?.toIntOrNull()
        return PruneOptions(n("keep-last"), n("keep-hourly"), n("keep-daily"), n("keep-weekly"), n("keep-monthly"), n("keep-yearly"))
    }

    fun loadPreview() {
        error = null
        preview = null
        val options = options()
        val guest = vmid.toIntOrNull()
        scope.launch {
            wb.fetch { it.prunePreview(tool.node, tool.storage, options, guest) }
                .onSuccess { preview = it }
                .onFailure { error = it.message }
        }
    }

    // Start from the storage's own retention settings, as the web UI does.
    LaunchedEffect(tool) {
        if (fields != null) return@LaunchedEffect
        val current = wb.fetch { it.storageDefinition(tool.storage) }.getOrNull()?.get("prune-backups")
        fields = PruneOptions.parse(current).counts.associate { (k, n) -> k to n?.toString().orEmpty() }
        loadPreview()
    }

    val opts = options()
    val removed = preview.orEmpty().filter { it.removed }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ToolHeader("Prune backups on ${tool.storage}", onBack = nav.back)
        BusyBar(state.busy)
        MessageLine(state.message, wb::clearMessage)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text(
                    "How many backups to keep per guest. Empty boxes don't count; protected backups are always kept.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PRUNE_LABELS.forEach { (key, label) ->
                        NumField(
                            fields?.get(key).orEmpty(),
                            { v -> fields = fields.orEmpty() + (key to v.filter(Char::isDigit).take(4)); preview = null },
                            label,
                            Modifier.width(110.dp).testTag("prune-$key"),
                        )
                    }
                    NumField(
                        vmid,
                        { v -> vmid = v.filter(Char::isDigit).take(9); preview = null },
                        "Only guest",
                        Modifier.width(110.dp).testTag("prune-vmid"),
                    )
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = ::loadPreview, enabled = fields != null, modifier = Modifier.testTag("prune-preview")) {
                        Text("Preview")
                    }
                    Button(
                        onClick = { confirm = true },
                        enabled = preview != null && removed.isNotEmpty() && state.busy == null,
                        modifier = Modifier.testTag("prune-go"),
                    ) { Text("Remove ${removed.size}") }
                }
            }
            error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
            if (!opts.prunes) item { Text("No keep count set: every backup is kept.", style = MaterialTheme.typography.bodySmall) }
            val list = preview
            if (list == null && error == null) item { Text("Loading...") }
            if (list != null && list.isEmpty()) item { Text("No backups on ${tool.storage}.") }
            items(list.orEmpty(), key = { it.volid }) { e ->
                Card(Modifier.fillMaxWidth().testTag("prune-entry-${e.name}")) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                listOfNotNull(e.type.uppercase().ifEmpty { null }, e.vmid?.toString()).joinToString(" ") +
                                    e.ctime?.let { " · ${formatStorageTime(it)}" }.orEmpty(),
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(e.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(
                            e.mark,
                            color = if (e.removed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }

    if (confirm) {
        ConfirmDialog(
            title = "Remove ${removed.size} backups?",
            text = "They are deleted from ${tool.storage} for good.",
            confirmLabel = "Remove",
            onConfirm = {
                val guest = vmid.toIntOrNull()
                wb.task("Prune backups on ${tool.storage}", tool.node, onDone = ::loadPreview) { it.pruneBackups(tool.node, tool.storage, opts, guest) }
            },
            onDismiss = { confirm = false },
        )
    }
}

// ---------------------------------------------------------------- add / edit storage

private val FIELD_LABELS = mapOf(
    "path" to "Directory on the node",
    "server" to "Server",
    "export" to "NFS export",
    "share" to "Share",
    "username" to "Username",
    "password" to "Password",
    "domain" to "Domain",
    "datastore" to "Datastore",
    "fingerprint" to "Certificate fingerprint",
    "namespace" to "Namespace",
    "pool" to "ZFS pool",
    "vgname" to "Volume group",
    "thinpool" to "Thin pool",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StorageFormScreen(wb: NodeWorkbench, tool: PveTool.StorageForm, nav: ToolNav) {
    val state by wb.state.collectAsState()
    val scope = rememberControllerScope()
    var form by remember {
        mutableStateOf(if (tool.storage == null) StorageForm("", StorageKind.DIR, setOf("iso", "vztmpl", "backup")) else null)
    }
    var loadError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tool) {
        val id = tool.storage ?: return@LaunchedEffect
        if (form != null) return@LaunchedEffect
        wb.fetch { it.storageDefinition(id) }
            .onSuccess { config ->
                form = StorageForm.fromConfig(config)
                if (form == null) loadError = "The app can't edit ${config["type"]} storage yet."
            }
            .onFailure { loadError = it.message }
    }
    var suggestions by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    fun suggest(field: String, block: (ProxmoxClient) -> List<String>) {
        scope.launch { wb.fetch(block).onSuccess { suggestions = suggestions + (field to it) } }
    }
    // What's on the node to pick from instead of typing.
    LaunchedEffect(form?.kind, form?.isNew) {
        val f = form ?: return@LaunchedEffect
        if (!f.isNew) return@LaunchedEffect
        when (f.kind) {
            StorageKind.ZFS -> suggest("pool") { it.scanZfs(tool.node) }
            StorageKind.LVM, StorageKind.LVMTHIN -> suggest("vgname") { it.scanLvm(tool.node) }
            else -> Unit
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ToolHeader(if (tool.storage == null) "Add storage" else "Edit storage ${tool.storage}", onBack = nav.back)
        BusyBar(state.busy)
        MessageLine(state.message, wb::clearMessage)
        val f = form
        if (f == null) {
            Text(loadError ?: "Loading...", modifier = Modifier.padding(16.dp))
            return@Column
        }
        val problem = f.validate()
        Column(
            Modifier.verticalScroll(rememberScrollState()).fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (f.isNew) {
                OutlinedTextField(
                    value = f.id,
                    onValueChange = { form = f.copy(id = it.trim()) },
                    label = { Text("ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("storage-id"),
                )
                Dropdown("Type", StorageKind.entries.map { it.name to it.label }, f.kind.name, "storage-type") { name ->
                    val kind = StorageKind.valueOf(name)
                    suggestions = emptyMap()
                    form = f.copy(kind = kind, content = f.content.filter { it in kind.contents }.toSet().ifEmpty { setOf(kind.contents.first()) })
                }
            } else {
                Text("${f.kind.label} storage", fontWeight = FontWeight.SemiBold)
            }

            for (field in f.kind.fields) {
                val fixed = !f.isNew && field in f.kind.fixedFields
                val secret = field == "password"
                OutlinedTextField(
                    value = f[field],
                    onValueChange = { form = f.copy(fields = f.fields + (field to it)) },
                    label = { Text(FIELD_LABELS[field].orEmpty() + if (secret && !f.isNew) " (blank = unchanged)" else "") },
                    singleLine = true,
                    readOnly = fixed,
                    enabled = !fixed,
                    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                    modifier = Modifier.fillMaxWidth().testTag("storage-field-$field"),
                )
                val options = suggestions[field].orEmpty()
                if (options.isNotEmpty() && !fixed) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        options.forEach { option ->
                            SuggestionChip(
                                onClick = {
                                    form = f.copy(fields = f.fields + (field to option))
                                    if (field == "vgname" && f.kind == StorageKind.LVMTHIN) suggest("thinpool") { it.scanLvmThin(tool.node, option) }
                                },
                                label = { Text(option) },
                                modifier = Modifier.testTag("storage-suggest-$field-$option"),
                            )
                        }
                    }
                }
                if (field == "server" && f.kind == StorageKind.NFS && f.isNew) {
                    TextButton(
                        onClick = { suggest("export") { it.scanNfs(tool.node, f["server"].trim()) } },
                        enabled = f["server"].isNotBlank(),
                        modifier = Modifier.testTag("storage-find-exports"),
                    ) { Text("Find exports") }
                }
            }

            Text("Content", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                f.kind.contents.forEach { c ->
                    androidx.compose.material3.FilterChip(
                        selected = c in f.content,
                        onClick = { form = f.copy(content = if (c in f.content) f.content - c else f.content + c) },
                        label = { Text(stoContentLabel(c)) },
                        modifier = Modifier.testTag("storage-content-$c"),
                    )
                }
            }
            CheckRow("Enabled", f.enabled, Modifier.testTag("storage-enabled")) { form = f.copy(enabled = it) }
            if (f.kind == StorageKind.DIR) {
                CheckRow("Shared (the same files on every node)", f.shared, Modifier.testTag("storage-shared")) { form = f.copy(shared = it) }
            }
            if ("backup" in f.content) {
                Text("Backup retention (empty = keep all)", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val counts = f.prune.counts.toMap()
                    PRUNE_LABELS.forEach { (key, label) ->
                        NumField(
                            counts[key]?.toString().orEmpty(),
                            { v -> form = f.copy(prune = f.prune.withCount(key, v.filter(Char::isDigit).take(4).toIntOrNull())) },
                            label,
                            Modifier.width(110.dp).testTag("storage-$key"),
                        )
                    }
                }
            }
            problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(
                onClick = {
                    val label = if (f.isNew) "Add storage ${f.id}" else "Update storage ${f.id}"
                    wb.change(label, onDone = nav.back) { c -> if (f.isNew) c.createStorage(f) else c.updateStorage(f) }
                },
                enabled = problem == null && state.busy == null,
                modifier = Modifier.fillMaxWidth().testTag("storage-save"),
            ) { Text(if (f.isNew) "Add storage" else "Save") }
        }
    }
}
