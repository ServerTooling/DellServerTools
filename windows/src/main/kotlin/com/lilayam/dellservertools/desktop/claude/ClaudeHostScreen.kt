package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.DeckFolders
import com.lilayam.dellservertools.core.claude.FolderSplit
import com.lilayam.dellservertools.core.claude.DeckInputs
import com.lilayam.dellservertools.core.claude.DeckNavigator
import com.lilayam.dellservertools.core.claude.DeckNow
import com.lilayam.dellservertools.core.claude.DeckPage
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.LiveState
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.core.claude.target
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope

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

/** Where the user is on each PC's deck, kept for the life of the app so a chat or Builds opened from a folder comes back to it. */
internal object ClaudeDeckNavs {
    private val byProfile = java.util.concurrent.ConcurrentHashMap<String, DeckNavigator>()
    fun of(profileId: String): DeckNavigator = byProfile.getOrPut(profileId) { DeckNavigator() }
}

/** A Linux PC's Claude folders through its Benchyard Agent (the Android ClaudeHostScreen, the "Control Deck"). */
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
    ClaudeHostContent(profile, controller, onBack, onEdit, onChat, onMemory, client, toMark, onBuilds, onSearch,
        nav = ClaudeDeckNavs.of(profile.id)) { alerts?.seen(profile.id, it) }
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
    nav: DeckNavigator = remember { DeckNavigator() },
    onSeen: (List<LiveSession>) -> Unit = {},
) {
    // Plain values, not `by`: the lists below must not see a newer state halfway through laying themselves out. In Compose
    // Desktop's UI tests the state is written from background threads, which made a list ask for an item that was gone.
    val state = controller.state.collectAsState().value
    val live = controller.live.state.collectAsState().value
    val prefsState = controller.prefs.state.collectAsState().value
    val navState = nav.state.collectAsState().value
    val connectionSummary = controller.connections.summary.collectAsState().value
    val memoryScope = rememberControllerScope()
    val memory = remember(profile.id) { MemoryController(memoryScope) }
    val capture by memory.state.collectAsState()
    var remembering by remember { mutableStateOf(false) }
    var savedNote by remember { mutableStateOf<String?>(null) }
    var newFolder by remember { mutableStateOf(false) }
    val sessions by controller.sessions.state.collectAsState()

    val inputs = DeckInputs(state.folders, state.chats, live)
    val prefs = prefsState.prefs.takeIf { prefsState.editable }
    val rows = remember(state.folders, state.chats, live, prefs) { DeckFolders.rows(inputs, prefs) }
    val prefsPending = prefsState.pending(state.info?.hasFolderPrefs == true)
    val split = remember(rows, prefs, prefsPending) { if (prefsPending) FolderSplit(emptyList(), emptyList()) else DeckFolders.split(rows, prefs) }
    val model = remember(state.folders, state.chats, live, prefs, state.error, state.info) {
        DeckNow.build(inputs, prefs, loadFailed = state.error != null, loading = state.info == null && state.error == null)
    }
    val page = navState.page
    val opened = navState.folder?.let { n -> rows.firstOrNull { it.name == n } }
    val inFolder = page == DeckPage.FOLDERS && opened != null
    androidx.compose.runtime.LaunchedEffect(page, state.info?.hasAssistant) {
        if (page == DeckPage.SYSTEM && state.info?.hasAssistant == true) controller.connections.peek()
    }

    Row(Modifier.fillMaxSize()) {
        DeckMenu(page, nav::select)
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (inFolder) {
                    OutlinedButton(onClick = nav::closeFolder, modifier = Modifier.heightIn(min = 48.dp).testTag("folder-back")) { Text("Back to folders") }
                    Column(Modifier.weight(1f)) {
                        Text(opened!!.name, style = MaterialTheme.typography.headlineSmall)
                        Text(opened.folder.path.replace(Regex("^[A-Za-z]:|^/home/[^/]+"), "~"), style = MaterialTheme.typography.labelLarge)
                    }
                    FolderMenu(opened, state, controller, nav, onChat, sessions.open, { remembering = true }, prefs != null)
                } else {
                    OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp).testTag("back")) { Text("Back") }
                    Column(Modifier.weight(1f)) {
                        Text(state.info?.hostname?.ifBlank { null } ?: profile.displayName, style = MaterialTheme.typography.headlineSmall)
                        Text(if (state.info?.hasChat == true) "Claude · Linux PC" else "Claude · Remote Control", style = MaterialTheme.typography.labelLarge)
                    }
                    OutlinedButton(onClick = controller::reload, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-refresh")) { Text("Refresh") }
                    OutlinedButton(onClick = onEdit, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-edit")) { Text("Edit") }
                }
            }
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { err ->
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(err, color = MaterialTheme.colorScheme.error, fontFamily = FontFamily.Monospace, fontSize = 14.sp,
                            modifier = Modifier.testTag("claude-error"))
                        if (state.needsPairing) {
                            Button(onClick = onEdit, modifier = Modifier.padding(top = 10.dp).heightIn(min = 48.dp).testTag("claude-repair")) { Text("Pair again") }
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val nowSeconds = remember(rows) { System.currentTimeMillis() / 1000 }
                when {
                    page == DeckPage.NOW -> NowPage(
                        model, state, live, toMark, prefs != null, inputs::openChats,
                        NowActions(
                            openFolder = nav::openFolder, openRun = { onBuilds(it) }, openChat = onChat,
                            openSessions = controller.sessions::show, retry = controller::reload,
                            dismissFinished = controller.live::dismissFinished, unpin = controller.prefs::unpin,
                            trust = if (state.info?.hasTrust == true) controller::trust else null,
                        ),
                        onSeen, profile.id,
                    )
                    inFolder -> FolderPage(opened!!, state, live, controller, onChat, prefs != null, nowSeconds)
                    page == DeckPage.FOLDERS -> FoldersPage(
                        split, prefsState.editable, nowSeconds, navState, nav,
                        FoldersActions(open = nav::openFolder, show = controller.prefs::show, hide = controller.prefs::hide,
                            pin = controller.prefs::pin, unpin = controller.prefs::unpin, newFolder = { newFolder = true }),
                        loading = prefsPending,
                    )
                    else -> SystemPage(
                        profile, state, connectionSummary,
                        live.sessions.count { it.run != null && it.state == LiveState.WORKING },
                        SystemActions(
                            openBuilds = { onBuilds(null) }, openMemory = onMemory, openSearch = onSearch,
                            openConnections = controller.connections::show, remember = { remembering = true },
                            checkUpdate = controller::checkUpdate, update = controller::update,
                        ),
                        savedNote,
                    )
                }
            }
        }
    }
    val connections = controller.connections.state.collectAsState().value
    if (connections.open) ConnectionsDialog(connections, controller.connections::hide)
    if (newFolder) NewFolderDialog(state, onCreate = controller::create, onDismiss = { newFolder = false })
    if (remembering) {
        RememberDialog(
            capture.capture,
            onSave = { t -> client?.let { memory.capture(it, t) } },
            onDismiss = { remembering = false; memory.clearCapture() },
        )
        androidx.compose.runtime.LaunchedEffect(capture.capture) {
            (capture.capture as? CaptureStatus.Saved)?.let {
                savedNote = "Saved as ${it.name}."
                remembering = false
                memory.clearCapture()
            }
        }
    }
    if (sessions.open) {
        SessionsDialog(
            sessions, currentChat = null,
            onOpen = { s -> controller.sessions.hide(); onChat(sessions.folder, s.target()) },
            onNew = { controller.sessions.hide(); onChat(sessions.folder, ChatTarget.New) },
            onArchive = controller.sessions::archive,
            onArchiveStoppingRemoteControl = { controller.sessions.archive(it, true, stopRemoteControl = true) },
            onKeepRemoteControl = controller.sessions::keepRemoteControl, onShowArchived = controller.sessions::showArchived,
            // The folder rows count the active sessions: archiving or moving one changes that.
            onDismiss = { controller.sessions.hide(); controller.reload() },
            canMove = state.info?.hasMoveToRemoteControl == true,
            onMove = { s -> controller.sessions.moveToRemoteControl(sessions.folder, s) { controller.reload() } },
            canRename = state.info?.hasRenameSession == true,
            onRename = { s, title -> controller.sessions.rename(sessions.folder, s, title) },
        )
    }
}

/** The side menu: Now, Folders, System (no Speak here: voice is phone-only). */
@Composable
private fun DeckMenu(page: DeckPage, onSelect: (DeckPage) -> Unit) {
    NavigationRail(Modifier.testTag("deck-menu")) {
        DeckPage.entries.forEach { p ->
            val glyph = when (p) {
                DeckPage.NOW -> "◆"
                DeckPage.FOLDERS -> "▤"
                DeckPage.SYSTEM -> "▣"
            }
            NavigationRailItem(
                selected = page == p, onClick = { onSelect(p) },
                icon = { Text(glyph, fontSize = 20.sp, modifier = Modifier.semantics { contentDescription = p.label }) },
                label = { Text(p.label, fontSize = 14.sp) },
                alwaysShowLabel = true,
                modifier = Modifier.testTag("deck-tab-${p.name.lowercase()}"),
            )
        }
    }
}

@Composable
internal fun StateDot(color: Color, label: String, size: Int = 12) {
    Box(Modifier.size(size.dp).semantics { contentDescription = label }.background(color, androidx.compose.foundation.shape.CircleShape))
}

@Composable
internal fun FolderMenu(
    row: com.lilayam.dellservertools.core.claude.FolderRow, state: ClaudeHostUiState, controller: ClaudeHostController,
    nav: DeckNavigator, onChat: (String, ChatTarget) -> Unit, sessionsOpen: Boolean, remember: () -> Unit, editable: Boolean,
) {
    val f = row.folder
    var open by remember { mutableStateOf(false) }
    val busy = f.name in state.busy
    val hasSessions = state.info?.hasSessions == true
    val legacyInApp = state.info?.hasChat == true && !hasSessions && f.mode == com.lilayam.dellservertools.core.claude.ClaudeMode.IN_APP
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp).testTag("folder-open-menu")) { Text("Menu ⋮") }
        DropdownMenu(open, { open = false }) {
            val done = { open = false }
            if (!legacyInApp && f.health != ClaudeHealth.OFFLINE) MenuEntry("Restart Remote Control", "restart-${f.name}", !busy, done) { controller.restart(f.name) }
            MenuEntry(if (f.autostart) "Auto start on reboot: on" else "Auto start on reboot: off", "autostart-${f.name}", !busy, done) {
                controller.setAutostart(f.name, !f.autostart)
            }
            MenuEntry(if (f.name in state.logShown) "Hide log" else "Show full log", "log-${f.name}", !busy, done) { controller.log(f.name) }
            if (hasSessions && state.info?.hasMoveToRemoteControl == true) MenuEntry("Move to Remote Control", "move-${f.name}", true, done) { controller.sessions.show(f.name) }
            if (hasSessions && state.info?.hasRenameSession == true) MenuEntry("Rename session", "rename-${f.name}", true, done) { controller.sessions.show(f.name) }
            MenuEntry("Remember this", "remember-this", true, done) { remember() }
            if (editable) {
                if (row.pinned) MenuEntry("Unpin folder", "unpin-${f.name}", true, done) { controller.prefs.unpin(f.name) }
                else MenuEntry("Pin folder", "pin-${f.name}", true, done) { controller.prefs.pin(f.name) }
                MenuEntry("Hide folder", "hide-${f.name}", true, done) { controller.prefs.hide(f.name); nav.closeFolder() }
            }
        }
    }
}

@Composable
private fun MenuEntry(label: String, tag: String, enabled: Boolean, done: () -> Unit, click: () -> Unit) {
    DropdownMenuItem(text = { Text(label, fontSize = 15.sp) }, enabled = enabled, onClick = { done(); click() },
        modifier = Modifier.heightIn(min = 48.dp).testTag(tag))
}
