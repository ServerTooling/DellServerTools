package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeFolderDisk
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.ClaudeSessionStats
import com.lilayam.dellservertools.core.claude.ClaudeStats
import com.lilayam.dellservertools.core.claude.ClaudeStatsFormat
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.Pressure
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.core.claude.target
import com.lilayam.dellservertools.desktop.ExternalLinks
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object DeckColors {
    val ok = Color(0xFF2E7D32)
    val warn = Color(0xFFB26A00)
    val bad = Color(0xFFC62828)
    val off = Color(0xFF9E9E9E)
    val feed = Color(0xFF16171A)
    fun of(h: ClaudeHealth) = when (h) {
        ClaudeHealth.ONLINE -> ok
        ClaudeHealth.INPUT_REQUIRED -> warn
        ClaudeHealth.OFFLINE -> off
    }
}

private val prettyModels = mapOf(
    "claude-opus-5-5" to "Opus 5.5", "claude-sonnet-5-5" to "Sonnet 5.5",
    "claude-haiku-5-5" to "Haiku 5.5", "claude-fable-5-2" to "Fable 5.2",
)

/** A Linux PC's Claude folders through its claude-rc agent (the Android ClaudeHostScreen, the "Control Deck"). */
@Composable
fun ClaudeHostScreen(
    services: Services,
    profile: ServerProfile,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onMemory: () -> Unit = {},
    /** The Builds screen, at its list (null) or at one build. */
    onBuilds: (runId: String?) -> Unit = {},
    onSearch: () -> Unit = {},
    onChat: (folder: String, target: ChatTarget) -> Unit,
    alerts: NeedsYouPoller? = null,
    /** The app's window is on screen (not minimized or hidden): only then does what the deck shows count as seen. */
    windowShown: Boolean = true,
) {
    val scope = rememberControllerScope()
    val controller = remember(profile.id) { ClaudeHostController(scope) }
    val client = remember(profile) { ClaudeAccess.client(services, profile) }
    DisposableEffect(controller, client) {
        if (client != null) {
            controller.open(client)
            controller.startAutoRefresh()
        }
        onDispose { }
    }
    if (client == null) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${profile.displayName} isn't paired with this computer yet.", modifier = Modifier.testTag("claude-unpaired"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
                Button(onClick = onEdit, modifier = Modifier.testTag("claude-repair")) { Text("Pair") }
            }
        }
        return
    }
    val live by controller.live.state.collectAsState()
    // What the deck really had on screen counts as seen: the tray doesn't announce it again. A minimized window
    // keeps refreshing, but nobody sees it, so the tray must still announce.
    val openedAt = remember(controller) { controller.live.state.value.generation }
    val toMark = if (alerts == null) null else SessionAlerts.seenOnDeck(live, openedAt, windowShown)
    ClaudeHostContent(profile, controller, onBack, onEdit, onChat, onMemory, client, toMark, onBuilds, onSearch) { alerts?.seen(profile.id, it) }
}

@Composable
internal fun ClaudeHostContent(
    profile: ServerProfile,
    controller: ClaudeHostController,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onChat: (folder: String, target: ChatTarget) -> Unit,
    onMemory: () -> Unit = {},
    client: com.lilayam.dellservertools.core.claude.ClaudeHostClient? = null,
    toMark: List<LiveSession>? = null,
    onBuilds: (runId: String?) -> Unit = {},
    onSearch: () -> Unit = {},
    onSeen: (List<LiveSession>) -> Unit = {},
) {
    // Plain values, not `by`: the list below must not see a newer state halfway through laying itself out. In Compose
    // Desktop's UI tests the state is written from background threads, which made the list ask for an item that was gone.
    val state = controller.state.collectAsState().value
    val memoryScope = rememberControllerScope()
    val memory = remember(profile.id) { MemoryController(memoryScope) }
    val capture by memory.state.collectAsState()
    var remembering by remember { mutableStateOf(false) }
    var savedNote by remember { mutableStateOf<String?>(null) }
    val sessions by controller.sessions.state.collectAsState()
    val live = controller.live.state.collectAsState().value
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
            Column(Modifier.weight(1f)) {
                Text(state.info?.hostname?.ifBlank { null } ?: profile.displayName, style = MaterialTheme.typography.headlineSmall)
                Text(if (state.info?.hasChat == true) "Claude · Linux PC" else "Claude · Remote Control", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(onClick = controller::reload, modifier = Modifier.testTag("claude-refresh")) { Text("Refresh") }
            OutlinedButton(onClick = onEdit, modifier = Modifier.testTag("claude-edit")) { Text("Edit") }
        }
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 16.dp), // top: + the empty first item's spacing
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f).testTag("claude-folders"),
        ) {
            // Keys keep each item's remembered state (the usage card's Folders/Sessions toggle) when banners come and go above it;
            // "deck/" can not clash with a folder name.
            claudeAlertItems(state.info?.apiKeyPresent == true, live, state.folders, toMark = toMark, onSeen = onSeen, onRun = onBuilds)
            if (state.info?.hasAssistant == true) {
                item(key = "deck/home-${profile.id}") { HomeCard(state.info.hasQuickQuestion, onChat, controller.connections::show) }
            }
            if (state.info?.hasRuns == true) item(key = "deck/builds-${profile.id}") { BuildsCard { onBuilds(null) } }
            item(key = "deck/header-${profile.id}") { HostHeader(profile, state, controller) }
            state.stats?.let { s -> item(key = "deck/health-${profile.id}") { HostHealth(s) } }
            state.usage?.let { u -> item(key = "deck/usage-${profile.id}") { UsageCard(u) } }
            if (state.info?.hasSearch == true) item(key = "deck/search-${profile.id}") { SearchCard(onOpen = onSearch) }
            if (state.info?.hasMemory == true) item(key = "deck/memory-${profile.id}") { MemoryCard(savedNote, onOpen = onMemory, onRemember = { remembering = true }) }
            state.error?.let { err ->
                item(key = "deck/error") {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text(err, color = MaterialTheme.colorScheme.error, fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                                modifier = Modifier.testTag("claude-error"))
                            if (state.needsPairing) {
                                Button(onClick = onEdit, modifier = Modifier.padding(top = 10.dp).testTag("claude-repair")) { Text("Pair again") }
                            }
                        }
                    }
                }
            }
            if (state.info != null) item(key = "deck/new-node-${profile.id}") { NewNode(state, controller) }
            if (state.info != null && state.folders.isEmpty() && state.error == null) {
                item(key = "deck/no-folders") { Text("No folders in ~/repos yet. Clone one above.", fontFamily = FontFamily.Monospace) }
            }
            if (state.folders.isNotEmpty()) item(key = "deck/folders-label") { Text("FOLDERS [${state.folders.size}]", style = MaterialTheme.typography.labelLarge) }
            items(state.folders, key = { it.name }) { f ->
                FolderCard(
                    f, f.name in state.busy, state.output[f.name], state.stats?.session(f.name), state.stats?.disk(f.name), controller,
                    hasChat = state.info?.hasChat == true, logShown = f.name in state.logShown,
                    hasSessions = state.info?.hasSessions == true,
                    inAppChats = state.chats[f.name].orEmpty().filter { !it.archived && !it.movedToRemoteControl },
                    onSessions = { controller.sessions.show(f.name) },
                    onChat = { target -> onChat(f.name, target) },
                )
            }
            item(key = "deck/footer") {
                Text("TAILNET ONLY · OWNER-LOCKED · PAIRED", fontFamily = FontFamily.Monospace, fontSize = 10.sp, letterSpacing = 3.sp,
                    color = DeckColors.off, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
    val connections = controller.connections.state.collectAsState().value
    if (connections.open) ConnectionsDialog(connections, controller.connections::hide)
    if (remembering) {
        RememberDialog(
            capture.capture,
            onSave = { t -> client?.let { memory.capture(it, t) } },
            onDismiss = { remembering = false; memory.clearCapture() },
        )
        androidx.compose.runtime.LaunchedEffect(capture.capture) {
            if (capture.capture is CaptureStatus.Saved) {
                val saved = capture.capture as CaptureStatus.Saved
                remembering = false
                memory.clearCapture()
                savedNote = "Saved as ${saved.name}."
            }
        }
    }
    if (sessions.open) {
        SessionsDialog(
            sessions, currentChat = null,
            onOpen = { s -> controller.sessions.hide(); onChat(sessions.folder, s.target()) },
            onNew = { controller.sessions.hide(); onChat(sessions.folder, ChatTarget.New) },
            onArchive = controller.sessions::archive, onShowArchived = controller.sessions::showArchived,
            // The folder cards count the active sessions: archiving or moving one changes that.
            onDismiss = { controller.sessions.hide(); controller.reload() },
            canMove = state.info?.hasMoveToRemoteControl == true,
            onMove = { s -> controller.sessions.moveToRemoteControl(sessions.folder, s) { controller.reload() } },
            canRename = state.info?.hasRenameSession == true,
            onRename = { s, title -> controller.sessions.rename(sessions.folder, s, title) },
        )
    }
}

@Composable
private fun StatusDot(color: Color, size: Int = 10) {
    Box(Modifier.size(size.dp).background(color, CircleShape))
}

@Composable
private fun DeckCard(modifier: Modifier = Modifier, accent: Color? = null, content: @Composable () -> Unit) {
    Card(modifier.fillMaxWidth().then(if (accent != null) Modifier.border(1.dp, accent, RoundedCornerShape(12.dp)) else Modifier)) {
        Column(Modifier.padding(16.dp)) { content() }
    }
}

@Composable
private fun HostHeader(profile: ServerProfile, state: ClaudeHostUiState, controller: ClaudeHostController) {
    DeckCard {
        val info = state.info
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(if (info != null) DeckColors.ok else if (state.error != null) DeckColors.bad else DeckColors.off)
            Text("${profile.host}:${profile.port}", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
            Text(if (state.needsPairing) "NOT PAIRED" else "PAIRED", color = if (state.needsPairing) DeckColors.bad else DeckColors.ok,
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.testTag("claude-paired"))
        }
        if (info != null) {
            Text("Agent ${info.agentVersion} · API v${info.apiVersion}", fontSize = 12.sp,
                modifier = Modifier.padding(start = 20.dp, top = 4.dp).testTag("claude-agent-version"))
            state.defaults?.let { d ->
                // Informational only: the Claude app sets permission mode, model and effort per session.
                Text("New sessions: model ${prettyModels[d.model] ?: d.model} · effort ${d.effort}", fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp, modifier = Modifier.padding(start = 20.dp).testTag("claude-defaults"))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                val update = state.update
                if (update?.available == true) {
                    Button(onClick = controller::update, enabled = !state.updating, modifier = Modifier.testTag("claude-update")) {
                        Text(if (state.updating) "Updating…" else "Update to ${update.latest}")
                    }
                } else {
                    OutlinedButton(onClick = controller::checkUpdate, enabled = !state.updating, modifier = Modifier.testTag("claude-check-update")) {
                        Text(if (state.updating) "Restarting…" else "Check for agent update")
                    }
                }
            }
            state.updateStatus?.let {
                Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp).testTag("claude-update-status"))
            }
        }
    }
}

@Composable
private fun HostHealth(stats: ClaudeStats) {
    val h = stats.host
    DeckCard(Modifier.testTag("host-health")) {
        Text("HOST HEALTH", style = MaterialTheme.typography.labelLarge)
        Meter("CPU", h.cpuFraction, "cpu",
            "${ClaudeStatsFormat.percent(h.cpuPercent)} · ${h.cores} cores" +
                (h.load.takeIf { it.size == 3 }?.let { l -> " · load " + l.joinToString(" ") { String.format(Locale.US, "%.2f", it) } } ?: ""))
        Meter("RAM", h.memFraction, "ram",
            "${ClaudeStatsFormat.bytes(h.memUsedBytes)} of ${ClaudeStatsFormat.bytes(h.memTotalBytes)} · " +
                "${ClaudeStatsFormat.bytes(h.memAvailableBytes)} free" +
                (if (h.swapUsedBytes > 0) " · swap ${ClaudeStatsFormat.bytes(h.swapUsedBytes)}" else ""))
        Meter("DISK", h.diskFraction, "disk",
            "${ClaudeStatsFormat.bytes(h.diskUsedBytes)} of ${ClaudeStatsFormat.bytes(h.diskTotalBytes)} · " +
                "${ClaudeStatsFormat.bytes(h.diskFreeBytes)} free · ${h.diskPath}")
        h.uptimeSeconds?.let { up ->
            val since = h.bootTime?.let { t ->
                " · since " + DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault()).format(Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault()))
            } ?: ""
            Text("PC up ${ClaudeStatsFormat.duration(up)}$since", fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                modifier = Modifier.padding(top = 10.dp).testTag("host-uptime"))
        }
        if (stats.folders.isNotEmpty()) {
            val trees = stats.folders.sumOf { it.worktrees.size }
            Text(
                "Folders ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.sizeBytes })}" +
                    (if (trees > 0) " · worktrees ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.worktreesBytes })} in $trees" else ""),
                color = if (stats.folders.any { it.needsCleanup }) DeckColors.warn else Color.Unspecified,
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp).testTag("host-folders"),
            )
        }
        val headroom = stats.headroom
        val average = stats.averageSessionMemory
        Text(
            if (headroom == null || average == null) "No sessions running."
            else "${stats.sessions.size} running · room for ~$headroom more at ${ClaudeStatsFormat.bytes(average)} each (by RAM)",
            color = if (headroom != null && headroom < 2) DeckColors.warn else Color.Unspecified,
            fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp).testTag("host-headroom"),
        )
    }
}

@Composable
private fun Meter(label: String, fraction: Float, tag: String, detail: String) {
    val color = when (Pressure.of(fraction)) {
        Pressure.OK -> MaterialTheme.colorScheme.primary
        Pressure.HIGH -> DeckColors.warn
        Pressure.CRITICAL -> DeckColors.bad
    }
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(48.dp))
            LinearProgressIndicator(progress = { fraction }, color = color, modifier = Modifier.weight(1f).testTag("meter-$tag"))
        }
        Text(detail, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.padding(start = 48.dp, top = 3.dp).testTag("meter-$tag-detail"))
    }
}

/** The folder's disk use; clicking it lists the worktrees, and many or big ones are flagged for cleanup. */
@Composable
private fun FolderDisk(name: String, d: ClaudeFolderDisk) {
    var open by remember(name) { mutableStateOf(false) }
    val text = ClaudeStatsFormat.disk(d) + (if (d.needsCleanup) " · clean up?" else "") +
        (if (d.worktrees.isNotEmpty()) (if (open) "  ▾" else "  ▸") else "")
    Text(
        text, color = if (d.needsCleanup) DeckColors.warn else Color.Unspecified, fontFamily = FontFamily.Monospace, fontSize = 11.sp,
        modifier = Modifier.padding(start = 24.dp, top = 4.dp)
            .then(if (d.worktrees.isNotEmpty()) Modifier.clickable { open = !open } else Modifier)
            .testTag("disk-$name"),
    )
    if (open) {
        Column(Modifier.padding(start = 36.dp, top = 2.dp).testTag("worktrees-$name")) {
            d.worktrees.sortedByDescending { it.sizeBytes }.forEach { w ->
                Text(ClaudeStatsFormat.worktree(w), color = if (w.prunable) DeckColors.warn else Color.Unspecified,
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun NewNode(state: ClaudeHostUiState, controller: ClaudeHostController) {
    var open by remember { mutableStateOf(false) }
    var clone by remember { mutableStateOf(true) }
    var value by remember { mutableStateOf("") }
    DeckCard {
        Text(if (open) "− NEW NODE" else "+ NEW NODE", fontFamily = FontFamily.Monospace, fontSize = 12.sp, letterSpacing = 2.sp,
            modifier = Modifier.fillMaxWidth().clickable { open = !open }.testTag("claude-new-node"))
        if (open) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                FilterChip(clone, { clone = true }, label = { Text("Clone repo") }, modifier = Modifier.testTag("claude-kind-clone"))
                FilterChip(!clone, { clone = false }, label = { Text("New folder") }, modifier = Modifier.testTag("claude-kind-new"))
            }
            OutlinedTextField(
                value, { value = it }, singleLine = true,
                label = { Text(if (clone) "GitHub repository" else "Folder name") },
                placeholder = { Text(if (clone) "owner/repo" else "folder-name") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("claude-create-input"),
            )
            Text(
                if (clone) "GitHub owner/repo, or its https:// or git@ URL. Cloned into ~/repos over the PC's SSH key."
                else "Letters, numbers, - _ . : creates ~/repos/<name> with git init.",
                fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp),
            )
            Button(onClick = { controller.create(value, clone) }, enabled = value.isNotBlank() && !state.creating,
                modifier = Modifier.padding(top = 8.dp).testTag("claude-create")) {
                Text(if (state.creating) (if (clone) "Cloning…" else "Creating…") else if (clone) "Clone" else "Create")
            }
            state.createError?.let {
                Text("ERR: $it", color = DeckColors.bad, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp).testTag("claude-create-output"))
            }
            state.createOutput?.let {
                Text(it, color = DeckColors.ok, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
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
    controller: ClaudeHostController,
    hasChat: Boolean,
    logShown: Boolean,
    hasSessions: Boolean,
    inAppChats: List<ClaudeChatInfo>,
    onSessions: () -> Unit,
    onChat: (ChatTarget) -> Unit,
) {
    // An older agent (before 1.4.0): a folder runs Remote Control or in-app chats, switched on the card.
    val legacy: (Boolean) -> Unit = { new -> onChat(if (new) ChatTarget.New else ChatTarget.Last) }
    if (hasChat && !hasSessions && f.mode == ClaudeMode.IN_APP) {
        InAppFolderCard(f, busy, output, disk, controller, legacy)
        return
    }
    var feedOpen by remember(f.name) { mutableStateOf(false) }
    val showFeed = feedOpen || f.health == ClaudeHealth.INPUT_REQUIRED
    DeckCard(Modifier.testTag("folder-${f.name}"), accent = if (f.health == ClaudeHealth.INPUT_REQUIRED) DeckColors.warn else null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(DeckColors.of(f.health), 12)
            Text(f.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
            Text(if (busy) "WORKING" else f.health.label.uppercase(), color = if (busy) Color.Unspecified else DeckColors.of(f.health),
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.testTag("health-${f.name}"))
        }
        Text(f.detail.ifBlank { f.path }, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(start = 24.dp, top = 6.dp))
        if (usage != null && f.health != ClaudeHealth.OFFLINE) {
            Text(ClaudeStatsFormat.session(usage), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                modifier = Modifier.padding(start = 24.dp, top = 4.dp).testTag("stats-${f.name}"))
        }
        disk?.let { FolderDisk(f.name, it) }
        if (hasChat && !hasSessions) ModeSwitch(f, busy, controller, legacy)
        val link = f.link
        if (f.health == ClaudeHealth.ONLINE && link != null && ExternalLinks.isSafe(link)) {
            Button(onClick = { ExternalLinks.open(link) }, modifier = Modifier.padding(start = 24.dp, top = 10.dp).testTag("open-${f.name}")) {
                Text(if (f.linkOpensSession) "OPEN SESSION ↗" else "NEW SESSION +")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            // Only what makes sense now: a stopped folder can be started, a running one restarted or stopped.
            if (f.health == ClaudeHealth.OFFLINE) {
                Button(onClick = { controller.start(f.name) }, enabled = !busy, modifier = Modifier.testTag("start-${f.name}")) { Text("Start") }
            } else {
                OutlinedButton(onClick = { controller.restart(f.name) }, enabled = !busy, modifier = Modifier.testTag("restart-${f.name}")) { Text("Restart") }
                OutlinedButton(onClick = { controller.stop(f.name) }, enabled = !busy, modifier = Modifier.testTag("stop-${f.name}")) { Text("Stop") }
            }
            OutlinedButton(onClick = { controller.log(f.name) }, enabled = !busy, modifier = Modifier.testTag("log-${f.name}")) {
                Text(if (logShown) "Hide log" else "Log")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
            Checkbox(f.autostart, { controller.setAutostart(f.name, it) }, enabled = !busy, modifier = Modifier.testTag("autostart-${f.name}"))
            Text("Auto start on reboot", fontSize = 12.sp)
        }
        if (hasSessions) InAppSessions(f, busy, inAppChats, onChat, onSessions)
        if (f.health == ClaudeHealth.INPUT_REQUIRED) {
            Column(Modifier.fillMaxWidth().padding(top = 10.dp).border(1.dp, DeckColors.warn, RoundedCornerShape(3.dp)).padding(12.dp)) {
                Text("⚠ INPUT REQUIRED. READ THE SCREEN, THEN ANSWER:", color = DeckColors.warn, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 8.dp)) {
                    ClaudeKey.entries.forEach { k ->
                        OutlinedButton(onClick = { controller.sendKey(f.name, k) }, enabled = !busy,
                            modifier = Modifier.testTag("key-${k.wire}-${f.name}")) { Text(k.label) }
                    }
                }
            }
        }
        if (f.screen.isNotBlank()) {
            Text(if (showFeed) "▾ TERMINAL FEED" else "▸ TERMINAL FEED", fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                modifier = Modifier.padding(top = 12.dp).clickable { feedOpen = !feedOpen }.testTag("feed-toggle-${f.name}"))
            if (showFeed) Feed(f.screen, Color(0xFFBFEFFF), "feed-${f.name}")
        }
        if (busy) CircularProgressIndicator(Modifier.padding(top = 8.dp).size(18.dp), strokeWidth = 2.dp)
        output?.takeIf { it.isNotBlank() }?.let { Feed(it, Color(0xFFD7FFE9), "output-${f.name}") }
    }
}

/**
 * In-app sessions next to Remote Control (agent 1.4.0+): Chat opens the session used last, or asks what to open while
 * Remote Control runs here; Sessions lists every conversation in the folder. (No Speak: voice is phone-only.)
 */
@Composable
private fun InAppSessions(f: ClaudeFolder, busy: Boolean, chats: List<ClaudeChatInfo>, onChat: (ChatTarget) -> Unit, onSessions: () -> Unit) {
    var asking by remember(f.name) { mutableStateOf(false) }
    val rcRunning = f.mode != ClaudeMode.IN_APP && f.health != ClaudeHealth.OFFLINE
    val working = chats.count { it.busy }
    val summary = if (chats.isEmpty()) "none yet" else "${chats.size} session${if (chats.size == 1) "" else "s"}" + if (working > 0) " · $working working" else ""
    Text("IN-APP · ${summary.uppercase()}", fontFamily = FontFamily.Monospace, fontSize = 11.sp,
        modifier = Modifier.padding(top = 14.dp).testTag("inapp-${f.name}"))
    if (!f.trusted) {
        Text("To chat here, open Claude in this folder once on the PC and accept its trust question.", fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp).testTag("inapp-untrusted-${f.name}"))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 8.dp)) {
        // No open session to continue (none yet, or all archived): ask, never reopen an archived one by itself.
        Button(onClick = { if (rcRunning || chats.isEmpty()) asking = true else onChat(ChatTarget.Last) }, enabled = !busy && f.trusted,
            modifier = Modifier.testTag("chat-${f.name}")) { Text("Chat") }
        OutlinedButton(onClick = onSessions, enabled = !busy, modifier = Modifier.testTag("sessions-${f.name}")) { Text("Sessions") }
    }
    if (asking) {
        StartChatDialog(f.name, hasInApp = chats.isNotEmpty(), rcRunning = rcRunning,
            onSessions = { asking = false; onSessions() },
            onNew = { asking = false; onChat(ChatTarget.New) },
            onTakeOver = { asking = false; onChat(ChatTarget.TakeOver()) },
            onLast = { asking = false; onChat(ChatTarget.Last) },
            onDismiss = { asking = false })
    }
}

/** Remote Control | In-app (agents before 1.4.0), with the confirmation before a conversation moves. */
@Composable
private fun ModeSwitch(f: ClaudeFolder, busy: Boolean, controller: ClaudeHostController, onChat: (Boolean) -> Unit) {
    var asking by remember(f.name) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(start = 24.dp, top = 10.dp)) {
        listOf(ClaudeMode.REMOTE_CONTROL to "Remote Control", ClaudeMode.IN_APP to "In-app").forEach { (mode, label) ->
            FilterChip(f.mode == mode, { if (!busy && f.mode != mode) asking = true }, label = { Text(label) },
                modifier = Modifier.testTag("mode-${mode.wire}-${f.name}"))
        }
    }
    if (asking) {
        val toApp = f.mode == ClaudeMode.REMOTE_CONTROL
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(if (toApp) "Move this conversation into the app?" else "Move this conversation back to Remote Control?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (toApp) {
                        Text("1. Remote Control stops for ${f.name}. The Claude app will show it as ended.")
                        Text("2. The same conversation continues here, in chat.")
                    } else {
                        Text("1. Chats in this app stop for ${f.name}; their history stays here.")
                        Text("2. Remote Control starts and continues the same conversation in the Claude app.")
                    }
                    Text("Model, effort and permission mode are set in the Claude app.", fontSize = 12.sp)
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        asking = false
                        if (toApp) controller.setMode(f.name, ClaudeMode.IN_APP) { onChat(false) }
                        else controller.setMode(f.name, ClaudeMode.REMOTE_CONTROL)
                    }, modifier = Modifier.testTag("mode-confirm-${f.name}")) { Text(if (toApp) "Switch to in-app" else "Switch to Remote Control") }
                    if (toApp) {
                        TextButton(onClick = { asking = false; controller.setMode(f.name, ClaudeMode.IN_APP) { onChat(true) } },
                            modifier = Modifier.testTag("mode-new-${f.name}")) { Text("Start a new conversation instead") }
                    }
                    TextButton(onClick = { asking = false }) { Text("Cancel") }
                }
            },
        )
    }
}

/** A folder in in-app mode (agents before 1.4.0): chat here instead of Start/Stop. */
@Composable
private fun InAppFolderCard(f: ClaudeFolder, busy: Boolean, output: String?, disk: ClaudeFolderDisk?, controller: ClaudeHostController, onChat: (Boolean) -> Unit) {
    DeckCard(Modifier.testTag("folder-${f.name}")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(DeckColors.ok, 12)
            Text(f.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
            Text(if (busy) "WORKING" else "IN-APP", fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.testTag("health-${f.name}"))
        }
        Text("Chat here · ${f.path.replace(Regex("^/home/[^/]+"), "~")}", fontFamily = FontFamily.Monospace, fontSize = 12.sp,
            modifier = Modifier.padding(start = 24.dp, top = 6.dp))
        disk?.let { FolderDisk(f.name, it) }
        ModeSwitch(f, busy, controller, onChat)
        Button(onClick = { onChat(false) }, enabled = !busy, modifier = Modifier.padding(top = 12.dp).testTag("chat-${f.name}")) { Text("Chat") }
        if (busy) CircularProgressIndicator(Modifier.padding(top = 8.dp).size(18.dp), strokeWidth = 2.dp)
        output?.takeIf { it.isNotBlank() }?.let { Feed(it, Color(0xFFD7FFE9), "output-${f.name}") }
    }
}

@Composable
private fun Feed(text: String, color: Color, tag: String) {
    Box(
        Modifier.fillMaxWidth().padding(top = 10.dp).heightIn(max = 280.dp)
            // Stays a dark terminal in both themes, as the text colours are made for it.
            .background(DeckColors.feed, RoundedCornerShape(3.dp))
            .verticalScroll(rememberScrollState())
            .horizontalScroll(rememberScrollState())
            .padding(12.dp),
    ) {
        Text(text, color = color, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.testTag(tag))
    }
}
