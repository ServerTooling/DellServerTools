package com.lilayam.dellservertools.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.DeckFolders
import com.lilayam.dellservertools.core.claude.DeckInputs
import com.lilayam.dellservertools.core.claude.DeckNow
import com.lilayam.dellservertools.core.claude.DeckPage
import com.lilayam.dellservertools.core.claude.FolderSplit
import com.lilayam.dellservertools.core.claude.LiveState
import com.lilayam.dellservertools.core.claude.target
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.ScreenHeader

/**
 * A Linux PC's Claude Control Deck, through its Benchyard Agent: Now (what needs you first), Folders (My folders and
 * Hidden, and a folder opened) and System (health, use, tools and the agent), as a bottom bar.
 */
@Composable
fun ClaudeHostScreen(profile: ServerProfile, vms: AppViewModels) {
    val vm = vms.claude
    val state by vm.state.collectAsStateWithLifecycle()
    val sessions by vm.sessions.state.collectAsStateWithLifecycle()
    val live by vm.live.state.collectAsStateWithLifecycle()
    val prefsState by vm.prefs.state.collectAsStateWithLifecycle()
    val connectionSummary by vm.connections.summary.collectAsStateWithLifecycle()
    val toMark = ClaudeAlertEffects(profile, live) { vm.live.state.value }
    val memory: MemoryViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val capture by memory.state.collectAsStateWithLifecycle()
    var remembering by rememberSaveable { mutableStateOf(false) }
    var newFolder by rememberSaveable { mutableStateOf(false) }
    val navState by vm.nav.state.collectAsStateWithLifecycle()
    val page = navState.page
    val openName = navState.folder
    val openChat = { folder: String, speak: Boolean, target: ChatTarget ->
        vms.servers.navigate(Screen.ClaudeChat(profile.id, folder, speak, target))
    }

    LaunchedEffect(profile.id, profile.host, profile.port) {
        val client = vms.servers.claudeClient(profile)
        if (client == null) vms.servers.edit(profile) else vm.open(client)
    }
    // Like the page: refresh every 30 s while shown, and as soon as the app is back.
    PollWhileShown(enabled = true, intervalMs = 30_000) { vm.poll() }
    LaunchedEffect(state.message) {
        state.message?.let {
            vms.servers.showMessage(it)
            vm.clearMessage()
        }
    }
    // The System page's Connections row summarises what Home last said.
    LaunchedEffect(page, state.info?.hasAssistant) {
        if (page == DeckPage.SYSTEM && state.info?.hasAssistant == true) vm.connections.peek()
    }

    val inputs = DeckInputs(state.folders, state.chats, live)
    val prefs = prefsState.prefs.takeIf { prefsState.editable }
    val rows = remember(state.folders, state.chats, live, prefs) { DeckFolders.rows(inputs, prefs) }
    val prefsPending = prefsState.pending(state.info?.hasFolderPrefs == true)
    val split = remember(rows, prefs, prefsPending) { if (prefsPending) FolderSplit(emptyList(), emptyList()) else DeckFolders.split(rows, prefs) }
    val now = remember(state.folders, state.chats, live, prefs, state.error, state.info) {
        DeckNow.build(inputs, prefs, loadFailed = state.error != null, loading = state.info == null && state.error == null)
    }
    val opened = openName?.let { n -> rows.firstOrNull { it.name == n } }
    val inFolder = page == DeckPage.FOLDERS && opened != null
    BackHandler(enabled = inFolder) { vm.nav.closeFolder() }
    val open = vm.nav::openFolder
    val folderData = opened?.let { r -> folderData(r, state, live, prefs != null) }
    val folderActions = opened?.let { r -> folderActions(r.name, vm, openChat, { remembering = true }, vm.nav::closeFolder,
        canTrust = state.info?.hasTrust == true) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (inFolder && folderData != null && folderActions != null) {
                ScreenHeader(
                    title = opened!!.name,
                    eyebrow = opened.folder.path.replace(Regex("^/home/[^/]+"), "~"),
                    onBack = vm.nav::closeFolder,
                ) { FolderMenu(folderData, folderActions) }
            } else {
                ScreenHeader(
                    title = state.info?.hostname?.ifBlank { null } ?: profile.displayName,
                    eyebrow = if (state.info?.hasChat == true) "Claude · Linux PC" else "Claude · Remote Control",
                    onBack = { vms.servers.back() },
                ) {
                    IconButton(onClick = { vm.reload() }, modifier = Modifier.testTag("claude-refresh")) {
                        Icon(Icons.Filled.Refresh, "Refresh")
                    }
                    IconButton(onClick = { vms.servers.edit(profile) }, modifier = Modifier.testTag("claude-edit")) {
                        Icon(Icons.Filled.Edit, "Edit ${profile.displayName}")
                    }
                }
            }
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Deck.cyan)
            state.error?.let { err ->
                Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
                    DeckCard(accent = Deck.down) {
                        Text(err, color = Deck.downText, fontFamily = Deck.mono, fontSize = BodySp, modifier = Modifier.testTag("claude-error"))
                        if (state.needsPairing) {
                            Button(onClick = { vms.servers.edit(profile) }, modifier = Modifier.padding(top = 10.dp).heightIn(min = 48.dp).testTag("claude-repair")) {
                                Text("Pair again")
                            }
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val nowSeconds = remember(rows) { System.currentTimeMillis() / 1000 }
                when {
                    page == DeckPage.NOW -> NowPage(
                        profileId = profile.id, model = now, folders = state.folders,
                        apiKeyPresent = state.info?.apiKeyPresent == true, canPin = prefs != null,
                        chats = inputs::openChats,
                        hasAssistant = state.info?.hasAssistant == true, hasQuick = state.info?.hasQuickQuestion == true,
                        generation = live.generation, toMark = toMark,
                        actions = NowActions(
                            openFolder = open,
                            openRun = { vms.servers.navigate(Screen.Builds(profile.id, it)) },
                            openChat = openChat, openSessions = vm.sessions::show,
                            retry = vm::reload, dismissFinished = vm.live::dismissFinished, unpin = vm.prefs::unpin,
                            trust = if (state.info?.hasTrust == true) vm::trust else null,
                        ),
                    )
                    inFolder && folderData != null && folderActions != null -> FolderPage(folderData, folderActions, nowSeconds)
                    page == DeckPage.FOLDERS -> FoldersPage(
                        split, prefsState.editable, nowSeconds, navState, vm.nav,
                        FoldersActions(open = open, show = vm.prefs::show, hide = vm.prefs::hide, pin = vm.prefs::pin,
                            unpin = vm.prefs::unpin, newFolder = { newFolder = true }),
                        loading = prefsPending,
                    )
                    else -> SystemPage(
                        profile, state, connectionSummary, live.sessions.count { it.run != null && it.state == LiveState.WORKING },
                        SystemActions(
                            openBuilds = { vms.servers.navigate(Screen.Builds(profile.id)) },
                            openMemory = { vms.servers.navigate(Screen.Memory(profile.id)) },
                            openSearch = { vms.servers.navigate(Screen.Search(profile.id)) },
                            openConnections = vm.connections::show,
                            remember = { remembering = true },
                            checkUpdate = vm::checkUpdate, update = vm::update,
                        ),
                    )
                }
            }
            DeckBar(page, vm.nav::select)
        }
    }
    val connections by vm.connections.state.collectAsStateWithLifecycle()
    if (connections.open) ConnectionsDialog(connections, vm.connections::hide)
    if (newFolder) NewFolderDialog(state, onCreate = vm::create, onDismiss = { newFolder = false })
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
            onArchive = vm.sessions::archive,
            onArchiveStoppingRemoteControl = { vm.sessions.archive(it, true, stopRemoteControl = true) },
            onKeepRemoteControl = vm.sessions::keepRemoteControl, onShowArchived = vm.sessions::showArchived,
            // The folder rows count the active sessions: archiving or moving one changes that.
            onDismiss = { vm.sessions.hide(); vm.reload() },
            canMove = state.info?.hasMoveToRemoteControl == true,
            onMove = { s -> vm.sessions.moveToRemoteControl(sessions.folder, s) { vm.reload() } },
            canRename = state.info?.hasRenameSession == true,
            onRename = { s, title -> vm.sessions.rename(sessions.folder, s, title) })
    }
}

private fun folderData(
    r: com.lilayam.dellservertools.core.claude.FolderRow, state: ClaudeHostUiState,
    live: com.lilayam.dellservertools.core.claude.LiveSessionsState, editable: Boolean,
): FolderPageData {
    val inputs = DeckInputs(state.folders, state.chats, live)
    return FolderPageData(
        row = r, busy = r.name in state.busy, output = state.output[r.name], logShown = r.name in state.logShown,
        usage = state.stats?.session(r.name), disk = state.stats?.disk(r.name), chats = inputs.openChats(r.name),
        waitingSessions = live.needsYou.filter { it.folder == r.name && it.run == null },
        hasChat = state.info?.hasChat == true, hasSessions = state.info?.hasSessions == true, editable = editable,
        canMove = state.info?.hasMoveToRemoteControl == true, canRename = state.info?.hasRenameSession == true,
        folders = state.folders,
    )
}

private fun folderActions(
    name: String, vm: ClaudeHostViewModel,
    openChat: (String, Boolean, ChatTarget) -> Unit, remember: () -> Unit, back: () -> Unit, canTrust: Boolean,
) = FolderActions(
    start = { vm.start(name) }, stop = { vm.stop(name) }, restart = { vm.restart(name) }, log = { vm.log(name) },
    sendKey = { vm.sendKey(name, it) }, setAutostart = { vm.setAutostart(name, it) }, openChat = openChat,
    openSessions = { vm.sessions.show(name) }, remember = remember,
    pin = { vm.prefs.pin(name) }, unpin = { vm.prefs.unpin(name) }, hide = { vm.prefs.hide(name); back() },
    setMode = { mode, then -> vm.setMode(name, mode, then) },
    trust = if (canTrust) ({ then -> vm.trust(name, then) }) else null,
)

/** The bottom bar: Now, Folders, System. */
@Composable
private fun DeckBar(page: DeckPage, onSelect: (DeckPage) -> Unit) {
    val c = Blueprint.colors
    Column {
        HorizontalDivider(color = c.line)
        NavigationBar(containerColor = c.background, tonalElevation = 0.dp, modifier = Modifier.testTag("deck-bar")) {
            DeckPage.entries.forEach { p ->
                val icon: ImageVector = when (p) {
                    DeckPage.NOW -> Icons.Outlined.AutoAwesome
                    DeckPage.FOLDERS -> Icons.Outlined.Folder
                    DeckPage.SYSTEM -> Icons.Outlined.Dns
                }
                NavigationBarItem(
                    selected = page == p, onClick = { onSelect(p) },
                    icon = { Icon(icon, null) },
                    label = { Text(p.label, fontSize = 14.sp) },
                    alwaysShowLabel = true,
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = c.accentText, selectedTextColor = c.accentText, indicatorColor = c.accent.copy(alpha = 0.25f),
                        unselectedIconColor = c.muted, unselectedTextColor = c.muted,
                    ),
                    modifier = Modifier.testTag("deck-tab-${p.name.lowercase()}"),
                )
            }
        }
    }
}
