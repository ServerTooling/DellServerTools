package com.lilayam.dellservertools.ui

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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeFolderDisk
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeKey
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
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, titleContentColor = Deck.text),
                title = {
                    Column {
                        Text("CLAUDE // REMOTE CONTROL", color = Deck.cyan, fontFamily = Deck.mono, fontSize = 10.sp, letterSpacing = 3.sp)
                        Text(
                            "CONTROL DECK",
                            color = Deck.text,
                            fontFamily = Deck.mono,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 20.sp,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { vms.servers.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Deck.text) }
                },
                actions = {
                    IconButton(onClick = { vm.reload() }, modifier = Modifier.testTag("claude-refresh")) {
                        Icon(Icons.Filled.Refresh, "Refresh", tint = Deck.cyan)
                    }
                    IconButton(onClick = { vms.servers.edit(profile) }) {
                        Icon(Icons.Filled.Edit, "Edit ${profile.displayName}", tint = Deck.dim)
                    }
                },
            )
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Deck.cyan)
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.weight(1f).testTag("claude-folders"),
            ) {
                item { HostHeader(profile, state, vm) }
                state.stats?.let { s -> item { HostHealth(s) } }
                state.error?.let { err ->
                    item {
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
                    item { NewNode(state, vm) }
                }
                if (state.info != null && state.folders.isEmpty() && state.error == null) {
                    item { Text("No folders in ~/repos yet. Clone one above.", color = Deck.dim, fontFamily = Deck.mono) }
                }
                items(state.folders, key = { it.name }) { f ->
                    FolderCard(f, f.name in state.busy, state.output[f.name], state.stats?.session(f.name), state.stats?.disk(f.name), vm)
                }
                item {
                    Text(
                        "TAILNET ONLY · OWNER-LOCKED · PAIRED",
                        color = Deck.dim, fontFamily = Deck.mono, fontSize = 10.sp, letterSpacing = 3.sp,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
            }
        }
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
        Text(info?.hostname?.ifBlank { null } ?: profile.host, color = Deck.text, fontFamily = Deck.sans,
            fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        Text("${profile.host}:${profile.port}", color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp)
        if (info != null) {
            Text(
                "AGENT ${info.agentVersion} · API v${info.apiVersion}",
                color = Deck.cyan, fontFamily = Deck.mono, fontSize = 11.sp, letterSpacing = 1.sp,
                modifier = Modifier.padding(top = 6.dp).testTag("claude-agent-version"),
            )
            state.defaults?.let { d ->
                // Informational: the Claude app sets permission mode, model and effort per session.
                Text(
                    "New sessions: model ${prettyModels[d.model] ?: d.model} · effort ${d.effort}",
                    color = Deck.violet, fontFamily = Deck.mono, fontSize = 11.sp,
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
        Text("HOST HEALTH", color = Deck.cyan, fontFamily = Deck.mono, fontSize = 11.sp, letterSpacing = 3.sp)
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
        Pressure.OK -> Deck.ok
        Pressure.HIGH -> Deck.wait
        Pressure.CRITICAL -> Deck.down
    }
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Deck.text, fontFamily = Deck.mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.width(48.dp))
            LinearProgressIndicator(
                progress = { fraction }, color = color, trackColor = Deck.track,
                modifier = Modifier.weight(1f).height(8.dp).testTag("meter-$tag"),
            )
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
) {
    val color = Deck.of(f.health)
    val healthText = when (f.health) {
        ClaudeHealth.ONLINE -> Deck.okText
        ClaudeHealth.INPUT_REQUIRED -> Deck.waitText
        ClaudeHealth.OFFLINE -> Deck.downText
    }
    var feedOpen by remember(f.name) { mutableStateOf(false) }
    val showFeed = feedOpen || f.health == ClaudeHealth.INPUT_REQUIRED
    val uri = LocalUriHandler.current
    DeckCard(Modifier.testTag("folder-${f.name}"), accent = if (f.health == ClaudeHealth.OFFLINE) Deck.edge else color.copy(alpha = 0.5f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).background(color, RoundedCornerShape(2.dp)))
            Text(
                f.name, color = Deck.text, fontFamily = Deck.sans, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            )
            Text(
                if (busy) "WORKING" else f.health.label.uppercase(),
                color = if (busy) Deck.cyan else healthText, fontFamily = Deck.mono, fontSize = 10.sp, letterSpacing = 2.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .border(1.dp, if (busy) Deck.cyan else color, RoundedCornerShape(2.dp))
                    .padding(horizontal = 8.dp, vertical = 5.dp)
                    .testTag("health-${f.name}"),
            )
        }
        Text(f.detail.ifBlank { f.path }, color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp,
            modifier = Modifier.padding(start = 24.dp, top = 6.dp))
        if (usage != null && f.health != ClaudeHealth.OFFLINE) {
            Text(ClaudeStatsFormat.session(usage), color = Deck.violet, fontFamily = Deck.mono, fontSize = 11.sp,
                modifier = Modifier.padding(start = 24.dp, top = 4.dp).testTag("stats-${f.name}"))
        }
        disk?.let { FolderDisk(f.name, it) }
        if (f.health == ClaudeHealth.ONLINE && f.link != null) {
            Button(
                onClick = { uri.openUri(f.link) },
                colors = ButtonDefaults.buttonColors(containerColor = Deck.okBg, contentColor = Deck.okText),
                modifier = Modifier.padding(start = 24.dp, top = 10.dp).testTag("open-${f.name}"),
            ) { Text(if (f.linkOpensSession) "OPEN SESSION ↗" else "NEW SESSION +", fontFamily = Deck.mono, fontSize = 12.sp) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            DeckButton("Start", "start-${f.name}", busy, primary = true, Modifier.weight(1f)) { vm.start(f.name) }
            DeckButton("Restart", "restart-${f.name}", busy, modifier = Modifier.weight(1f)) { vm.restart(f.name) }
            DeckButton("Stop", "stop-${f.name}", busy, modifier = Modifier.weight(1f)) { vm.stop(f.name) }
            DeckButton("Log", "log-${f.name}", busy, modifier = Modifier.weight(1f)) { vm.log(f.name) }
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
