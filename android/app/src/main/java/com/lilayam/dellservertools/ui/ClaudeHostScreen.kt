package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.SectionLabel
import com.lilayam.dellservertools.ui.theme.SegmentedMeter
import com.lilayam.dellservertools.ui.theme.StatusBadge
import com.lilayam.dellservertools.ui.theme.Tone
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintColors
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.target
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeFolderDisk
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.ClaudeSessionStats
import com.lilayam.dellservertools.core.claude.ClaudeStats
import com.lilayam.dellservertools.core.claude.ClaudeStatsFormat
import com.lilayam.dellservertools.core.claude.Pressure
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The Control Deck page's colour roles, mapped onto the app theme so the page follows light and dark. */
private class DeckPalette(c: BlueprintColors) {
    val panel = c.card
    val edge = c.line
    val track = c.track
    val text = c.text
    val dim = c.muted
    val cyan = c.accentText
    val violet = c.text
    val accent = c.accent
    val onAccent = c.onAccent
    val ok = c.ok
    val okText = c.okText
    val okBg = c.okBg
    val wait = c.warn
    val waitText = c.warnText
    val down = c.bad
    val downText = c.badText
    val mono = BlueprintFonts.mono
    val sans = BlueprintFonts.sans

    fun of(h: ClaudeHealth) = when (h) {
        ClaudeHealth.ONLINE -> ok
        ClaudeHealth.INPUT_REQUIRED -> wait
        ClaudeHealth.OFFLINE -> down
    }
}

private val Deck: DeckPalette
    @Composable @ReadOnlyComposable
    get() = DeckPalette(Blueprint.colors)

private val prettyModels = mapOf(
    "claude-opus-5-5" to "Opus 5.5", "claude-sonnet-5-5" to "Sonnet 5.5",
    "claude-haiku-5-5" to "Haiku 5.5", "claude-fable-5-2" to "Fable 5.2",
)

/** A Linux PC's Claude Remote Control folders, through its claude-rc agent. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClaudeHostScreen(profile: ServerProfile, vms: AppViewModels) {
    val vm = vms.claude
    val state by vm.state.collectAsStateWithLifecycle()
    val sessions by vm.sessions.state.collectAsStateWithLifecycle()
    val live by vm.live.state.collectAsStateWithLifecycle()
    val toMark = ClaudeAlertEffects(profile, live) { vm.live.state.value }
    val memory: MemoryViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val capture by memory.state.collectAsStateWithLifecycle()
    var remembering by rememberSaveable { mutableStateOf(false) }
    val openChat = { folder: String, speak: Boolean, target: ChatTarget ->
        vms.servers.navigate(Screen.ClaudeChat(profile.id, folder, speak, target))
    }

    LaunchedEffect(profile.id, profile.host, profile.port) {
        val client = vms.servers.claudeClient(profile)
        if (client == null) vms.servers.edit(profile) else vm.open(client)
    }
    // Like the page: refresh every 30 s while shown.
    LaunchedEffect(profile.id) {
        while (true) {
            delay(30_000)
            vm.poll()
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            vms.servers.showMessage(it)
            vm.clearMessage()
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader(
                title = state.info?.hostname?.ifBlank { null } ?: profile.displayName,
                eyebrow = if (state.info?.hasChat == true) "Claude · Linux PC" else "Claude · Remote Control",
                onBack = { vms.servers.back() },
            ) {
                IconButton(onClick = { vm.reload() }, modifier = Modifier.testTag("claude-refresh")) {
                    Icon(Icons.Filled.Refresh, "Refresh")
                }
                IconButton(onClick = { vms.servers.edit(profile) }) {
                    Icon(Icons.Filled.Edit, "Edit ${profile.displayName}")
                }
            }
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Deck.cyan)
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, top = 2.dp, end = 16.dp, bottom = 16.dp), // top: + the empty first item's spacing
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f).testTag("claude-folders"),
            ) {
                claudeAlertItems(state.info?.apiKeyPresent == true, live, state.folders, profile.id, toMark,
                    onRun = { vms.servers.navigate(Screen.Builds(profile.id, it)) })
                if (state.info?.hasAssistant == true) {
                    item(key = "deck/home-${profile.id}") { HomeCard(state.info?.hasQuickQuestion == true, openChat, vm.connections::show) }
                }
                if (state.info?.hasRuns == true) {
                    item(key = "deck/builds-${profile.id}") { BuildsCard { vms.servers.navigate(Screen.Builds(profile.id)) } }
                }
                item(key = "deck/header-${profile.id}") { HostHeader(profile, state, vm) }
                state.stats?.let { s ->
                    item(key = "deck/health-label") { SectionLabel("Host health") }
                    item(key = "deck/health-${profile.id}") { HostHealth(s) }
                }
                state.usage?.let { u ->
                    item(key = "deck/usage-label") { SectionLabel("Claude use") }
                    item(key = "deck/usage-${profile.id}") { UsageCard(u) }
                }
                if (state.info?.hasSearch == true) {
                    item(key = "deck/search-label") { SectionLabel("Search") }
                    item(key = "deck/search-${profile.id}") { SearchCard(onOpen = { vms.servers.navigate(Screen.Search(profile.id)) }) }
                }
                if (state.info?.hasMemory == true) {
                    item(key = "deck/memory-label") { SectionLabel("Memory") }
                    item(key = "deck/memory-${profile.id}") { MemoryCard(count = null, onOpen = { vms.servers.navigate(Screen.Memory(profile.id)) }, onRemember = { remembering = true }) }
                }
                state.error?.let { err ->
                    item(key = "deck/error") {
                        DeckCard(accent = Deck.down) {
                            Text(err, color = Deck.downText, fontFamily = Deck.mono, fontSize = 13.sp, modifier = Modifier.testTag("claude-error"))
                            if (state.needsPairing) {
                                Button(onClick = { vms.servers.edit(profile) }, modifier = Modifier.padding(top = 10.dp).testTag("claude-repair")) {
                                    Text("Pair again")
                                }
                            }
                        }
                    }
                }
                if (state.info != null) {
                    item(key = "deck/new-node-${profile.id}") { NewNode(state, vm) }
                }
                if (state.info != null && state.folders.isEmpty() && state.error == null) {
                    item(key = "deck/no-folders") { Text("No folders in ~/repos yet. Clone one above.", color = Deck.dim, fontFamily = Deck.mono) }
                }
                if (state.folders.isNotEmpty()) item(key = "deck/folders-label") { SectionLabel("Folders [${state.folders.size}]") }
                items(state.folders, key = { it.name }) { f ->
                    FolderCard(f, f.name in state.busy, state.output[f.name], state.stats?.session(f.name), state.stats?.disk(f.name), vm,
                        hasChat = state.info?.hasChat == true, logShown = f.name in state.logShown,
                        hasSessions = state.info?.hasSessions == true, inAppChats = state.chats[f.name].orEmpty().filter { !it.archived && !it.movedToRemoteControl },
                        onSessions = { vm.sessions.show(f.name) },
                        onChat = { speak, target -> openChat(f.name, speak, target) })
                }
                item(key = "deck/footer") {
                    Text(
                        "Tailnet only · owner-locked · paired".uppercase(),
                        color = Deck.dim, fontFamily = Deck.mono, fontSize = 10.sp, letterSpacing = 3.sp,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
            }
        }
    }
    val connections by vm.connections.state.collectAsStateWithLifecycle()
    if (connections.open) ConnectionsDialog(connections, vm.connections::hide)
    if (remembering) {
        AlertDialog(
            onDismissRequest = { remembering = false; memory.clearCapture() },
            title = { Text("Remember this") },
            text = {
                CaptureForm(
                    initial = "", status = capture.capture,
                    onSave = { t -> vms.servers.claudeClient(profile)?.let { memory.capture(it, t) } },
                    onCancel = { remembering = false; memory.clearCapture() },
                )
            },
            confirmButton = {},
        )
        LaunchedEffect(capture.capture) {
            (capture.capture as? CaptureStatus.Saved)?.let {
                vms.servers.showMessage("Saved to memory as ${it.name}.")
                remembering = false
                memory.clearCapture()
            }
        }
    }
    if (sessions.open) {
        SessionsSheet(sessions, currentChat = null,
            onOpen = { s ->
                vm.sessions.hide()
                openChat(sessions.folder, false, s.target())
            },
            onNew = { vm.sessions.hide(); openChat(sessions.folder, false, ChatTarget.New) },
            onArchive = vm.sessions::archive, onShowArchived = vm.sessions::showArchived,
            // The folder cards count the active sessions: archiving or moving one changes that.
            onDismiss = { vm.sessions.hide(); vm.reload() },
            canMove = state.info?.hasMoveToRemoteControl == true,
            onMove = { s -> vm.sessions.moveToRemoteControl(sessions.folder, s) { vm.reload() } },
            canRename = state.info?.hasRenameSession == true,
            onRename = { s, title -> vm.sessions.rename(sessions.folder, s, title) })
    }
}

@Composable
private fun DeckCard(modifier: Modifier = Modifier, accent: Color = Deck.edge, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(4.dp)
    Column(
        modifier
            .fillMaxWidth()
            .background(Deck.panel, shape)
            .border(BorderStroke(1.dp, accent), shape)
            .padding(16.dp),
    ) { content() }
}

@Composable
private fun HostHeader(profile: ServerProfile, state: ClaudeHostUiState, vm: ClaudeHostViewModel) {
    DeckCard {
        val info = state.info
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(if (info != null) Deck.ok else if (state.error != null) Deck.down else Blueprint.colors.off)
            Text(
                "${profile.host}:${profile.port}", style = BlueprintText.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            )
            if (!state.needsPairing) StatusBadge("Paired", Tone.OK) else StatusBadge("Not paired", Tone.BAD)
        }
        if (info != null) {
            Text(
                "Agent ${info.agentVersion} · API v${info.apiVersion}",
                style = BlueprintText.meta,
                modifier = Modifier.padding(start = 20.dp, top = 4.dp).testTag("claude-agent-version"),
            )
            state.defaults?.let { d ->
                // Informational: the Claude app sets permission mode, model and effort per session.
                Text(
                    "New sessions: model ${prettyModels[d.model] ?: d.model} · effort ${d.effort}",
                    color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp,
                    modifier = Modifier.padding(start = 20.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                val update = state.update
                if (update?.available == true) {
                    Button(onClick = vm::update, enabled = !state.updating, modifier = Modifier.testTag("claude-update")) {
                        Text(if (state.updating) "Updating…" else "Update to ${update.latest}")
                    }
                } else {
                    OutlinedButton(onClick = vm::checkUpdate, enabled = !state.updating, modifier = Modifier.testTag("claude-check-update")) {
                        Text(if (state.updating) "Restarting…" else "Check for agent update", fontFamily = Deck.mono, fontSize = 12.sp)
                    }
                }
            }
            state.updateStatus?.let {
                Text(it, color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp).testTag("claude-update-status"))
            }
        }
    }
}

@Composable
private fun HostHealth(stats: ClaudeStats) {
    val h = stats.host
    DeckCard(Modifier.testTag("host-health")) {
        Meter(
            "CPU", h.cpuFraction, "cpu",
            "${ClaudeStatsFormat.percent(h.cpuPercent)} · ${h.cores} cores" +
                (h.load.takeIf { it.size == 3 }?.let { l -> " · load " + l.joinToString(" ") { String.format(Locale.US, "%.2f", it) } } ?: ""),
        )
        Meter(
            "RAM", h.memFraction, "ram",
            "${ClaudeStatsFormat.bytes(h.memUsedBytes)} of ${ClaudeStatsFormat.bytes(h.memTotalBytes)} · " +
                "${ClaudeStatsFormat.bytes(h.memAvailableBytes)} free" +
                (if (h.swapUsedBytes > 0) " · swap ${ClaudeStatsFormat.bytes(h.swapUsedBytes)}" else ""),
        )
        Meter(
            "DISK", h.diskFraction, "disk",
            "${ClaudeStatsFormat.bytes(h.diskUsedBytes)} of ${ClaudeStatsFormat.bytes(h.diskTotalBytes)} · " +
                "${ClaudeStatsFormat.bytes(h.diskFreeBytes)} free · ${h.diskPath}",
        )
        h.uptimeSeconds?.let { up ->
            val since = h.bootTime?.let { t ->
                " · since " + DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault())
                    .format(Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault()))
            } ?: ""
            Text("PC up ${ClaudeStatsFormat.duration(up)}$since", color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp,
                modifier = Modifier.padding(top = 10.dp).testTag("host-uptime"))
        }
        if (stats.folders.isNotEmpty()) {
            val trees = stats.folders.sumOf { it.worktrees.size }
            Text(
                "Folders ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.sizeBytes })}" +
                    (if (trees > 0) " · worktrees ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.worktreesBytes })} in $trees" else ""),
                color = if (stats.folders.any { it.needsCleanup }) Deck.waitText else Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp).testTag("host-folders"),
            )
        }
        val running = stats.sessions.size
        val headroom = stats.headroom
        val average = stats.averageSessionMemory
        Text(
            when {
                headroom == null || average == null -> "No sessions running."
                else -> "$running running · room for ~$headroom more at ${ClaudeStatsFormat.bytes(average)} each (by RAM)"
            },
            color = if (headroom != null && headroom < 2) Deck.waitText else Deck.violet, fontFamily = Deck.mono, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp).testTag("host-headroom"),
        )
    }
}

/** The folder's disk use; tapping it lists the worktrees, and many or big ones are flagged for cleanup. */
@Composable
private fun FolderDisk(name: String, d: ClaudeFolderDisk) {
    var open by remember(name) { mutableStateOf(false) }
    val color = if (d.needsCleanup) Deck.waitText else Deck.dim
    val text = ClaudeStatsFormat.disk(d) + (if (d.needsCleanup) " · clean up?" else "") +
        (if (d.worktrees.isNotEmpty()) (if (open) "  ▾" else "  ▸") else "")
    Text(
        text, color = color, fontFamily = Deck.mono, fontSize = 11.sp,
        modifier = Modifier
            .padding(start = 24.dp, top = 4.dp)
            .then(if (d.worktrees.isNotEmpty()) Modifier.clickable { open = !open } else Modifier)
            .testTag("disk-$name"),
    )
    if (open) {
        Column(Modifier.padding(start = 36.dp, top = 2.dp).testTag("worktrees-$name")) {
            d.worktrees.sortedByDescending { it.sizeBytes }.forEach { w ->
                Text(ClaudeStatsFormat.worktree(w), color = if (w.prunable) Deck.waitText else Deck.dim, fontFamily = Deck.mono,
                    fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Meter(label: String, fraction: Float, tag: String, detail: String) {
    val color = when (Pressure.of(fraction)) {
        Pressure.OK -> Blueprint.colors.meter
        Pressure.HIGH -> Deck.wait
        Pressure.CRITICAL -> Deck.down
    }
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Deck.text, fontFamily = Deck.mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.width(48.dp))
            SegmentedMeter(fraction, Modifier.weight(1f).testTag("meter-$tag"), color = color)
        }
        Text(detail, color = Deck.dim, fontFamily = Deck.mono, fontSize = 11.sp,
            modifier = Modifier.padding(start = 48.dp, top = 3.dp).testTag("meter-$tag-detail"))
    }
}

@Composable
private fun NewNode(state: ClaudeHostUiState, vm: ClaudeHostViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    var clone by rememberSaveable { mutableStateOf(true) }
    var value by rememberSaveable { mutableStateOf("") }
    DeckCard {
        Text(
            if (open) "− NEW NODE" else "+ NEW NODE",
            color = Deck.cyan, fontFamily = Deck.mono, fontSize = 12.sp, letterSpacing = 2.sp,
            modifier = Modifier.fillMaxWidth().clickable { open = !open }.testTag("claude-new-node"),
        )
        if (open) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                listOf(true to "Clone repo", false to "New folder").forEachIndexed { i, (isClone, label) ->
                    SegmentedButton(
                        selected = clone == isClone,
                        onClick = { clone = isClone },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                        modifier = Modifier.testTag(if (isClone) "claude-kind-clone" else "claude-kind-new"),
                    ) { Text(label, fontFamily = Deck.mono, fontSize = 12.sp) }
                }
            }
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(if (clone) "GitHub repository" else "Folder name") },
                placeholder = { Text(if (clone) "owner/repo" else "folder-name") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri,
                ),
                textStyle = TextStyle(fontFamily = Deck.mono),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("claude-create-input"),
            )
            Text(
                if (clone) {
                    "GitHub owner/repo, or its https:// or git@ URL. Cloned into ~/repos over the PC's SSH key."
                } else {
                    "Letters, numbers, - _ . : creates ~/repos/<name> with git init."
                },
                color = Deck.dim, fontFamily = Deck.mono, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp),
            )
            Button(
                onClick = { vm.create(value, clone) },
                enabled = value.isNotBlank() && !state.creating,
                modifier = Modifier.padding(top = 8.dp).testTag("claude-create"),
            ) { Text(if (state.creating) (if (clone) "Cloning…" else "Creating…") else if (clone) "Clone" else "Create") }
            state.createError?.let {
                Text("ERR: $it", color = Deck.downText, fontFamily = Deck.mono, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp).testTag("claude-create-output"))
            }
            state.createOutput?.let {
                Text(it, color = Deck.okText, fontFamily = Deck.mono, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp).testTag("claude-create-output"))
            }
        }
    }
}

@Composable
private fun FolderCard(
    f: ClaudeFolder,
    busy: Boolean,
    output: String?,
    usage: ClaudeSessionStats?,
    disk: ClaudeFolderDisk?,
    vm: ClaudeHostViewModel,
    hasChat: Boolean = false,
    logShown: Boolean = false,
    hasSessions: Boolean = false,
    inAppChats: List<ClaudeChatInfo> = emptyList(),
    onSessions: () -> Unit = {},
    onChat: (speak: Boolean, target: ChatTarget) -> Unit = { _, _ -> },
) {
    // An older agent: a folder runs Remote Control or in-app chats, switched on the card.
    val legacy: (Boolean, Boolean) -> Unit = { speak, new -> onChat(speak, if (new) ChatTarget.New else ChatTarget.Last) }
    if (hasChat && !hasSessions && f.mode == ClaudeMode.IN_APP) {
        InAppFolderCard(f, busy, output, disk, vm, legacy)
        return
    }
    val color = Deck.of(f.health)
    var feedOpen by remember(f.name) { mutableStateOf(false) }
    val showFeed = feedOpen || f.health == ClaudeHealth.INPUT_REQUIRED
    val uri = LocalUriHandler.current
    DeckCard(Modifier.testTag("folder-${f.name}"), accent = if (f.health == ClaudeHealth.INPUT_REQUIRED) color else Deck.edge) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(if (f.health == ClaudeHealth.OFFLINE) Blueprint.colors.off else color, Modifier.size(12.dp))
            Text(
                f.name, color = Deck.text, fontFamily = Deck.sans, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            StatusBadge(
                if (busy) "WORKING" else f.health.label.uppercase(),
                when {
                    busy -> Tone.NEUTRAL
                    f.health == ClaudeHealth.ONLINE -> Tone.OK
                    f.health == ClaudeHealth.INPUT_REQUIRED -> Tone.WARN
                    else -> Tone.NEUTRAL
                },
                Modifier.testTag("health-${f.name}"),
            )
        }
        Text(f.detail.ifBlank { f.path }, color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp,
            modifier = Modifier.padding(start = 24.dp, top = 6.dp))
        if (usage != null && f.health != ClaudeHealth.OFFLINE) {
            Text(ClaudeStatsFormat.session(usage), color = Deck.violet, fontFamily = Deck.mono, fontSize = 11.sp,
                modifier = Modifier.padding(start = 24.dp, top = 4.dp).testTag("stats-${f.name}"))
        }
        disk?.let { FolderDisk(f.name, it) }
        if (hasChat && !hasSessions) ModeSwitch(f, busy, vm, legacy)
        if (f.health == ClaudeHealth.ONLINE && f.link != null) {
            Button(
                onClick = { uri.openUri(f.link) },
                colors = ButtonDefaults.buttonColors(containerColor = Deck.okBg, contentColor = Deck.okText),
                modifier = Modifier.padding(start = 24.dp, top = 10.dp).testTag("open-${f.name}"),
            ) { Text(if (f.linkOpensSession) "OPEN SESSION ↗" else "NEW SESSION +", fontFamily = Deck.mono, fontSize = 12.sp) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            // Only what makes sense now: a stopped folder can be started, a running one restarted or stopped.
            if (f.health == ClaudeHealth.OFFLINE) {
                DeckButton("Start", "start-${f.name}", busy, primary = true, Modifier.weight(2f)) { vm.start(f.name) }
            } else {
                DeckButton("Restart", "restart-${f.name}", busy, modifier = Modifier.weight(1f)) { vm.restart(f.name) }
                DeckButton("Stop", "stop-${f.name}", busy, modifier = Modifier.weight(1f)) { vm.stop(f.name) }
            }
            DeckButton(if (logShown) "Hide log" else "Log", "log-${f.name}", busy, modifier = Modifier.weight(1f)) { vm.log(f.name) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
            Checkbox(
                checked = f.autostart,
                onCheckedChange = { vm.setAutostart(f.name, it) },
                enabled = !busy,
                colors = CheckboxDefaults.colors(checkedColor = Deck.ok, uncheckedColor = Deck.dim, checkmarkColor = Deck.panel),
                modifier = Modifier.testTag("autostart-${f.name}"),
            )
            Text("AUTO START ON REBOOT", color = if (f.autostart) Deck.okText else Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp)
        }
        if (hasSessions) InAppSessions(f, busy, inAppChats, onChat, onSessions)
        if (f.health == ClaudeHealth.INPUT_REQUIRED) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .border(1.dp, Deck.wait.copy(alpha = 0.5f), RoundedCornerShape(3.dp))
                    .background(Deck.wait.copy(alpha = 0.08f), RoundedCornerShape(3.dp))
                    .padding(12.dp),
            ) {
                Text("⚠ INPUT REQUIRED. READ THE SCREEN, THEN ANSWER:", color = Deck.waitText, fontFamily = Deck.mono, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 8.dp)) {
                    ClaudeKey.entries.forEach { k ->
                        DeckButton(k.label, "key-${k.wire}-${f.name}", busy, modifier = Modifier.weight(1f)) { vm.sendKey(f.name, k) }
                    }
                }
            }
        }
        if (f.screen.isNotBlank()) {
            Text(
                if (showFeed) "▾ TERMINAL FEED" else "▸ TERMINAL FEED",
                color = Deck.dim, fontFamily = Deck.mono, fontSize = 11.sp, letterSpacing = 1.sp,
                modifier = Modifier.padding(top = 12.dp).clickable { feedOpen = !feedOpen }.testTag("feed-toggle-${f.name}"),
            )
            if (showFeed) Terminal(f.screen, Color(0xFFBFEFFF), "feed-${f.name}")
        }
        if (busy) CircularProgressIndicator(Modifier.padding(top = 8.dp).size(18.dp), color = Deck.cyan, strokeWidth = 2.dp)
        output?.takeIf { it.isNotBlank() }?.let { Terminal(it, Color(0xFFD7FFE9), "output-${f.name}") }
    }
}


/**
 * In-app sessions next to Remote Control (agent 1.4.0+): Chat and Speak open the session used last, or ask what to
 * open while Remote Control runs here; Sessions lists every conversation in the folder.
 */
@Composable
private fun InAppSessions(
    f: ClaudeFolder,
    busy: Boolean,
    chats: List<ClaudeChatInfo>,
    onChat: (Boolean, ChatTarget) -> Unit,
    onSessions: () -> Unit,
) {
    var asking by remember(f.name) { mutableStateOf<Boolean?>(null) }  // speak, while the dialog is up
    val rcRunning = f.mode != ClaudeMode.IN_APP && f.health != ClaudeHealth.OFFLINE
    val working = chats.count { it.busy }
    val summary = when {
        chats.isEmpty() -> "none yet"
        else -> "${chats.size} session${if (chats.size == 1) "" else "s"}" + if (working > 0) " · $working working" else ""
    }
    Text("IN-APP · $summary".uppercase(), color = Deck.dim, fontFamily = Deck.mono, fontSize = 11.sp, letterSpacing = 1.sp,
        modifier = Modifier.padding(top = 14.dp).testTag("inapp-${f.name}"))
    if (!f.trusted) {
        Text("To chat here, open Claude in this folder once on the PC and accept its trust question.",
            color = Deck.dim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp).testTag("inapp-untrusted-${f.name}"))
    }
    // No open session to continue (none yet, or all archived): ask, never reopen an archived one by itself.
    val tap = { speak: Boolean -> if (rcRunning || chats.isEmpty()) asking = speak else onChat(speak, ChatTarget.Last) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        DeckButton("Chat", "chat-${f.name}", busy || !f.trusted, primary = true, Modifier.weight(1f)) { tap(false) }
        DeckButton("Speak", "speak-${f.name}", busy || !f.trusted, primary = true, Modifier.weight(1f)) { tap(true) }
        DeckButton("Sessions", "sessions-${f.name}", busy, modifier = Modifier.weight(1f)) { onSessions() }
    }
    asking?.let { speak ->
        StartChatDialog(f.name, hasInApp = chats.isNotEmpty(), rcRunning = rcRunning,
            onSessions = { asking = null; onSessions() },
            onNew = { asking = null; onChat(speak, ChatTarget.New) },
            onTakeOver = { asking = null; onChat(speak, ChatTarget.TakeOver()) },
            onLast = { asking = null; onChat(speak, ChatTarget.Last) },
            onDismiss = { asking = null })
    }
}

/** Remote Control | In-app, with the confirmation the mockup shows before a conversation moves. */
@Composable
private fun ModeSwitch(f: ClaudeFolder, busy: Boolean, vm: ClaudeHostViewModel, onChat: (Boolean, Boolean) -> Unit) {
    var asking by remember(f.name) { mutableStateOf(false) }
    val shape = RoundedCornerShape(3.dp)
    Row(
        Modifier
            .padding(start = 24.dp, top = 10.dp)
            .border(1.dp, Deck.edge, shape),
    ) {
        listOf(ClaudeMode.REMOTE_CONTROL to "Remote Control", ClaudeMode.IN_APP to "In-app").forEach { (mode, label) ->
            val on = f.mode == mode
            Text(
                label.uppercase(),
                color = if (on) Deck.onAccent else Deck.dim,
                fontFamily = Deck.mono, fontSize = 11.sp,
                modifier = Modifier
                    .background(if (on) Deck.accent else Color.Transparent, shape)
                    .clickable(enabled = !busy && !on) { asking = true }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("mode-${mode.wire}-${f.name}"),
            )
        }
    }
    if (asking) {
        val toApp = f.mode == ClaudeMode.REMOTE_CONTROL
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(if (toApp) "Move this conversation into the app?" else "Move this conversation back to Remote Control?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (toApp) {
                        Text("1. Remote Control stops for ${f.name}. The Claude app will show it as ended.")
                        Text("2. The same conversation continues here, with chat and voice.")
                    } else {
                        Text("1. Chats in this app stop for ${f.name}; their history stays here.")
                        Text("2. Remote Control starts and continues the same conversation in the Claude app.")
                    }
                    Text(
                        if (toApp) "Pick each chat's permission mode from the chat. Model and effort stay as set in the Claude app."
                        else "Model, effort and permission mode are set in the Claude app.",
                        color = Deck.dim, fontSize = 12.sp,
                    )
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        asking = false
                        if (toApp) vm.setMode(f.name, ClaudeMode.IN_APP) { onChat(false, false) }
                        else vm.setMode(f.name, ClaudeMode.REMOTE_CONTROL)
                    }, modifier = Modifier.testTag("mode-confirm-${f.name}")) {
                        Text(if (toApp) "Switch to in-app" else "Switch to Remote Control")
                    }
                    if (toApp) {
                        TextButton(onClick = {
                            asking = false
                            vm.setMode(f.name, ClaudeMode.IN_APP) { onChat(false, true) }
                        }, modifier = Modifier.testTag("mode-new-${f.name}")) { Text("Start a new conversation instead") }
                    }
                    // In the same column: as the dialog's separate dismiss button it overlapped the long label above.
                    TextButton(onClick = { asking = false }) { Text("Cancel") }
                }
            },
        )
    }
}

/** A folder in in-app mode: chat and speak here instead of Start/Stop. */
@Composable
private fun InAppFolderCard(
    f: ClaudeFolder,
    busy: Boolean,
    output: String?,
    disk: ClaudeFolderDisk?,
    vm: ClaudeHostViewModel,
    onChat: (Boolean, Boolean) -> Unit,
) {
    DeckCard(Modifier.testTag("folder-${f.name}"), accent = Deck.edge) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(Deck.ok, Modifier.size(12.dp))
            Text(
                f.name, color = Deck.text, fontFamily = Deck.sans, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            StatusBadge(if (busy) "WORKING" else "IN-APP", if (busy) Tone.NEUTRAL else Tone.OK, Modifier.testTag("health-${f.name}"))
        }
        Text("Chat and voice here · ${f.path.replace(Regex("^/home/[^/]+"), "~")}", color = Deck.dim,
            fontFamily = Deck.mono, fontSize = 12.sp, modifier = Modifier.padding(start = 24.dp, top = 6.dp))
        disk?.let { FolderDisk(f.name, it) }
        ModeSwitch(f, busy, vm, onChat)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            DeckButton("Chat", "chat-${f.name}", busy, primary = true, Modifier.weight(1f)) { onChat(false, false) }
            DeckButton("Speak", "speak-${f.name}", busy, primary = true, Modifier.weight(1f)) { onChat(true, false) }
        }
        if (busy) CircularProgressIndicator(Modifier.padding(top = 8.dp).size(18.dp), color = Deck.cyan, strokeWidth = 2.dp)
        output?.takeIf { it.isNotBlank() }?.let { Terminal(it, Color(0xFFD7FFE9), "output-${f.name}") }
    }
}

@Composable
private fun Terminal(text: String, color: Color, tag: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .heightIn(max = 280.dp)
            // The feed stays a dark terminal in both themes, as the text colours are made for it.
            .background(Color(0xFF16171A), RoundedCornerShape(3.dp))
            .border(1.dp, Deck.edge, RoundedCornerShape(3.dp))
            .verticalScroll(rememberScrollState())
            .horizontalScroll(rememberScrollState())
            .padding(12.dp),
    ) {
        Text(text, color = color, fontFamily = Deck.mono, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.testTag(tag))
    }
}

@Composable
private fun DeckButton(
    label: String,
    tag: String,
    busy: Boolean,
    primary: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(3.dp)
    if (primary) {
        Button(
            onClick = onClick, enabled = !busy, shape = shape, contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Deck.accent, contentColor = Deck.onAccent),
            modifier = modifier.heightIn(min = 46.dp).testTag(tag),
        ) { Text(label.uppercase(), fontFamily = Deck.mono, fontSize = 11.sp, maxLines = 1) }
    } else {
        TextButton(
            onClick = onClick, enabled = !busy, shape = shape, contentPadding = PaddingValues(horizontal = 4.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = Deck.text),
            modifier = modifier.heightIn(min = 46.dp).border(1.dp, Deck.edge, shape).testTag(tag),
        ) { Text(label.uppercase(), fontFamily = Deck.mono, fontSize = 11.sp, maxLines = 1) }
    }
}
