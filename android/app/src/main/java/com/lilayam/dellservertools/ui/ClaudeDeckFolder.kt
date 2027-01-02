package com.lilayam.dellservertools.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeFolderDisk
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.ClaudeSessionStats
import com.lilayam.dellservertools.core.claude.ClaudeStatsFormat
import com.lilayam.dellservertools.core.claude.DeckFolders
import com.lilayam.dellservertools.core.claude.FolderRow
import com.lilayam.dellservertools.core.claude.FolderState
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.ListCard
import com.lilayam.dellservertools.ui.theme.ListRow
import com.lilayam.dellservertools.ui.theme.SectionLabel
import com.lilayam.dellservertools.ui.theme.StatusBadge
import com.lilayam.dellservertools.ui.theme.Tone

/** What a folder's page and menu can do; the screen wires these to the view model. */
internal class FolderActions(
    val start: () -> Unit,
    val stop: () -> Unit,
    val restart: () -> Unit,
    val log: () -> Unit,
    val sendKey: (ClaudeKey) -> Unit,
    val setAutostart: (Boolean) -> Unit,
    val openChat: (folder: String, speak: Boolean, target: ChatTarget) -> Unit,
    val openSessions: () -> Unit,
    val remember: () -> Unit,
    val pin: () -> Unit,
    val unpin: () -> Unit,
    val hide: () -> Unit,
    val setMode: (ClaudeMode, then: () -> Unit) -> Unit,
    /** Answers Claude's trust question for the folder, then runs the callback; null when the agent can't (no `trust`). */
    val trust: ((then: () -> Unit) -> Unit)? = null,
)

/** What a folder's page knows beyond the folder itself. */
internal class FolderPageData(
    val row: FolderRow,
    val busy: Boolean,
    val output: String?,
    val logShown: Boolean,
    val usage: ClaudeSessionStats?,
    val disk: ClaudeFolderDisk?,
    val chats: List<ClaudeChatInfo>,
    val waitingSessions: List<LiveSession>,
    val hasChat: Boolean,
    val hasSessions: Boolean,
    val editable: Boolean,
    val canMove: Boolean,
    val canRename: Boolean,
    val folders: List<ClaudeFolder>,
)

/** The top bar's ⋮ menu of an opened folder: the actions that have no room on the page. */
@Composable
internal fun FolderMenu(d: FolderPageData, a: FolderActions) {
    val f = d.row.folder
    var open by remember { mutableStateOf(false) }
    val legacyInApp = d.hasChat && !d.hasSessions && f.mode == ClaudeMode.IN_APP
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("folder-open-menu")) { Icon(Icons.Filled.MoreVert, "Folder menu") }
        DropdownMenu(open, { open = false }) {
            if (!legacyInApp && f.health != ClaudeHealth.OFFLINE) {
                MenuItem("Restart Remote Control", "restart-${f.name}", enabled = !d.busy) { open = false; a.restart() }
            }
            DropdownMenuItem(
                text = { Text("Auto start on reboot", fontSize = 16.sp) },
                trailingIcon = {
                    Switch(checked = f.autostart, onCheckedChange = { a.setAutostart(it) }, enabled = !d.busy,
                        modifier = Modifier.testTag("autostart-${f.name}"))
                },
                onClick = { if (!d.busy) a.setAutostart(!f.autostart) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("autostart-item-${f.name}"),
            )
            MenuItem(if (d.logShown) "Hide log" else "Show full log", "log-${f.name}", enabled = !d.busy) { open = false; a.log() }
            if (d.hasSessions && d.canMove) MenuItem("Move to Remote Control", "move-${f.name}") { open = false; a.openSessions() }
            if (d.hasSessions && d.canRename) MenuItem("Rename session", "rename-${f.name}") { open = false; a.openSessions() }
            MenuItem("Remember this", "remember-this") { open = false; a.remember() }
            if (d.editable) {
                if (d.row.pinned) MenuItem("Unpin folder", "unpin-${f.name}") { open = false; a.unpin() }
                else MenuItem("Pin folder", "pin-${f.name}") { open = false; a.pin() }
                MenuItem("Hide folder", "hide-${f.name}") { open = false; a.hide() }
            }
        }
    }
}

@Composable
private fun MenuItem(label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label, fontSize = 16.sp) }, onClick = onClick, enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).testTag(tag))
}

/** An opened folder: what needs you, Chat and Speak, then the details (sessions, Remote Control, feed, disk). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FolderPage(d: FolderPageData, a: FolderActions, nowSeconds: Long) {
    val c = Deck
    val f = d.row.folder
    val uri = LocalUriHandler.current
    val legacy = d.hasChat && !d.hasSessions
    val legacyInApp = legacy && f.mode == ClaudeMode.IN_APP
    var feedOpen by rememberSaveable(f.name) { mutableStateOf(false) }
    var diskOpen by rememberSaveable(f.name) { mutableStateOf(false) }
    val showFeed = feedOpen || f.health == ClaudeHealth.INPUT_REQUIRED
    val chatTap = rememberChatTap(f, d.chats, a.openChat, a.openSessions, a.trust)
    // An older agent without sessions: Chat opens the folder's chat, not a question (the either/or mode switch is shown).
    val tap: (Boolean) -> Unit = if (legacy) { speak -> a.openChat(f.name, speak, ChatTarget.Last) } else chatTap
    // The trust question is asked on the tap (sessions agents only: the older in-app mode switch checks trust itself).
    val canTrust = a.trust != null && d.hasSessions
    val canChat = (d.hasSessions || legacyInApp) && !d.busy && (f.trusted || canTrust)
    val waiting = f.health == ClaudeHealth.INPUT_REQUIRED
    val list = rememberLazyListState()
    // The answer card is inserted above whatever is on screen, usually a few seconds after Start was tapped further
    // down; a lazy list keeps its scroll position, so the card would land out of sight. Bring it into view.
    LaunchedEffect(f.name, waiting) { if (waiting) list.animateScrollToItem(0) }
    LazyColumn(
        state = list,
        contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.testTag("claude-folder-open"),
    ) {
        item(key = "state") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StateDot(c.of(d.row.state), d.row.state.label, hollow = d.row.state == FolderState.OFFLINE || d.row.state == FolderState.IDLE)
                Text(if (legacyInApp) "Chat and voice here · ${f.path.replace(Regex("^/home/[^/]+"), "~")}" else f.detail.ifBlank { f.path },
                    color = c.dim, fontSize = BodySp, modifier = Modifier.weight(1f))
                StatusBadge(
                    if (d.busy) "WORKING" else if (legacyInApp) "IN-APP" else f.health.label.uppercase(),
                    when {
                        d.busy -> Tone.NEUTRAL
                        legacyInApp -> Tone.OK
                        f.health == ClaudeHealth.ONLINE -> Tone.OK
                        f.health == ClaudeHealth.INPUT_REQUIRED -> Tone.WARN
                        else -> Tone.NEUTRAL
                    },
                    Modifier.testTag("health-${f.name}"),
                )
            }
        }
        if (f.health == ClaudeHealth.INPUT_REQUIRED || d.waitingSessions.isNotEmpty()) item(key = "needs-you") { WaitingCard(d, a) }
        if (legacy) item(key = "mode") { ModeSwitch(f, d.busy, a) { speak, new -> a.openChat(f.name, speak, if (new) ChatTarget.New else ChatTarget.Last) } }
        if (d.hasSessions || legacyInApp) {
            item(key = "chat") {
                if (!f.trusted) {
                    Text(if (canTrust) "Claude hasn't worked in this folder yet: Chat or Speak asks whether you trust it first."
                        else "To chat here, open Claude in this folder once on the PC and accept its trust question.", color = c.dim,
                        fontSize = BodySp, modifier = Modifier.padding(bottom = 8.dp).testTag("inapp-untrusted-${f.name}"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    DeckButton("Chat", "chat-${f.name}", !canChat, primary = true, Modifier.weight(1f)) { tap(false) }
                    DeckButton("Speak", "speak-${f.name}", !canChat, modifier = Modifier.weight(1f)) { tap(true) }
                }
            }
        }
        item(key = "details-label") { SectionLabel("Details") }
        item(key = "details") {
            ListCard {
                var first = true
                if (d.hasSessions) {
                    val latest = d.chats.maxByOrNull { it.updated }
                    DetailRow(Icons.AutoMirrored.Outlined.Notes, "Sessions", first, "sessions-${f.name}", onClick = a.openSessions) {
                        Text(DeckFolders.chatsSummary(d.chats.size, d.chats.count { it.busy }, latest?.title), color = c.dim, fontSize = BodySp,
                            modifier = Modifier.testTag("inapp-${f.name}"))
                    }
                    first = false
                }
                if (!legacyInApp) {
                    DetailRow(Icons.Outlined.SettingsRemote, "Remote Control", first, "rc-${f.name}", onClick = null, trailing = {
                        if (f.health == ClaudeHealth.OFFLINE) {
                            DeckButton("Start", "start-${f.name}", d.busy, primary = true) { a.start() }
                        } else {
                            DeckButton("Stop", "stop-${f.name}", d.busy) { a.stop() }
                        }
                    }) {
                        Text(if (f.health == ClaudeHealth.OFFLINE) "Not running" else "Running", color = if (f.health == ClaudeHealth.OFFLINE) c.dim else c.okText,
                            fontSize = BodySp)
                        val link = f.link
                        if (f.health == ClaudeHealth.ONLINE && link != null) {
                            TextButton(onClick = { uri.openUri(link) }, modifier = Modifier.heightIn(min = 48.dp).testTag("open-${f.name}")) {
                                Text(if (f.linkOpensSession) "Open session ↗" else "New session +", color = c.okText, fontSize = BodySp)
                            }
                        }
                    }
                    first = false
                }
                if (f.screen.isNotBlank()) {
                    DetailRow(Icons.Outlined.Terminal, "Terminal feed", first, "feed-toggle-${f.name}",
                        onClick = { feedOpen = !feedOpen }, expanded = showFeed) {
                        Text(f.screen.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty(), color = c.dim, fontSize = BodySp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                    first = false
                }
                d.disk?.let { disk ->
                    DetailRow(Icons.Outlined.Storage, "Disk and worktrees", first, "disk-${f.name}",
                        onClick = if (disk.worktrees.isNotEmpty()) ({ diskOpen = !diskOpen }) else null,
                        expanded = if (disk.worktrees.isNotEmpty()) diskOpen else null) {
                        Text(ClaudeStatsFormat.disk(disk) + (if (disk.needsCleanup) " · clean up?" else ""),
                            color = if (disk.needsCleanup) c.waitText else c.dim, fontSize = BodySp)
                    }
                    first = false
                }
            }
        }
        if (showFeed && f.screen.isNotBlank()) item(key = "feed") { Terminal(f.screen, Color(0xFFBFEFFF), "feed-${f.name}") }
        // The same keys again right under the question, so it can be answered where it is read.
        if (waiting && f.screen.isNotBlank()) item(key = "feed-keys") { AnswerKeys(f, d.busy, a, "feed-key") }
        if (diskOpen) d.disk?.let { disk ->
            item(key = "worktrees") {
                Column(Modifier.testTag("worktrees-${f.name}")) {
                    disk.worktrees.sortedByDescending { it.sizeBytes }.forEach { w ->
                        Text(ClaudeStatsFormat.worktree(w), color = if (w.prunable) c.waitText else c.dim, fontFamily = c.mono,
                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
        }
        if (d.usage != null && f.health != ClaudeHealth.OFFLINE) {
            item(key = "stats") {
                Text(ClaudeStatsFormat.session(d.usage), color = c.dim, fontFamily = c.mono, fontSize = BodySp,
                    modifier = Modifier.testTag("stats-${f.name}"))
            }
        }
        if (d.busy) item(key = "busy") { CircularProgressIndicator(Modifier.size(20.dp), color = c.cyan, strokeWidth = 2.dp) }
        d.output?.takeIf { it.isNotBlank() }?.let { out -> item(key = "output") { Terminal(out, Color(0xFFD7FFE9), "output-${f.name}") } }
    }
}

/** A row of the Details card: icon, title and body on the left; chevron, expander or [trailing] on the right. */
@Composable
private fun DetailRow(
    icon: ImageVector,
    title: String,
    first: Boolean,
    tag: String,
    onClick: (() -> Unit)?,
    expanded: Boolean? = null,
    trailing: (@Composable () -> Unit)? = null,
    body: @Composable () -> Unit,
) {
    val c = Deck
    ListRow(first, Modifier.heightIn(min = 64.dp).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).testTag(tag)) {
        Icon(icon, null, tint = c.dim)
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            body()
        }
        trailing?.invoke()
        if (trailing == null && onClick != null) {
            Icon(if (expanded == null) Icons.Filled.ChevronRight else if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                if (expanded == null) "Open" else if (expanded) "Collapse" else "Expand", tint = c.dim)
        }
    }
}

/** A folder asking for an answer: why, and the keys to answer with (the answer itself is read from the feed). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WaitingCard(d: FolderPageData, a: FolderActions) {
    val c = Deck
    val f = d.row.folder
    val uri = LocalUriHandler.current
    val now = System.currentTimeMillis() / 1000
    DeckCard(accent = c.wait) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StateDot(c.wait, "Needs you")
            Text("Waiting for your answer", color = c.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        d.waitingSessions.forEach { s ->
            val link = SessionAlerts.link(s, d.folders)
            Text((s.reason?.label ?: "Waiting") + (s.question?.let { " · $it" } ?: ""), color = c.waitText, fontSize = BodySp,
                modifier = Modifier.padding(top = 6.dp).testTag("folder-waiting-${s.sessionId}"))
            SessionAlerts.waited(s, now)?.let { Text(it, color = c.dim, fontSize = BodySp) }
            if (link != null) {
                Button(onClick = { uri.openUri(link) }, modifier = Modifier.padding(top = 6.dp).heightIn(min = 48.dp).testTag("folder-answer-${s.sessionId}")) {
                    Text("Answer in Claude")
                }
            }
        }
        if (f.health == ClaudeHealth.INPUT_REQUIRED) {
            Text("Read the terminal feed below, then answer:", color = c.waitText, fontSize = BodySp, modifier = Modifier.padding(top = 8.dp))
            AnswerKeys(f, d.busy, a, "key")
        }
    }
}

/** Yes, No, 1, 2 and Enter, each typed into the folder's terminal. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnswerKeys(f: ClaudeFolder, busy: Boolean, a: FolderActions, tagPrefix: String) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(top = 8.dp)) {
        ClaudeKey.entries.forEach { k ->
            DeckButton(k.label, "$tagPrefix-${k.wire}-${f.name}", busy, modifier = Modifier.heightIn(min = 48.dp)) { a.sendKey(k) }
        }
    }
}

/** Remote Control | In-app (agents before 1.4.0), with the confirmation before a conversation moves. */
@Composable
private fun ModeSwitch(f: ClaudeFolder, busy: Boolean, a: FolderActions, onChat: (speak: Boolean, new: Boolean) -> Unit) {
    var asking by remember(f.name) { mutableStateOf(false) }
    val shape = RoundedCornerShape(6.dp)
    Row(Modifier.border(1.dp, Deck.edge, shape)) {
        listOf(ClaudeMode.REMOTE_CONTROL to "Remote Control", ClaudeMode.IN_APP to "In-app").forEach { (mode, label) ->
            val on = f.mode == mode
            Text(
                label,
                color = if (on) Deck.onAccent else Deck.dim,
                fontFamily = Deck.mono, fontSize = BodySp,
                modifier = Modifier
                    .background(if (on) Deck.accent else Color.Transparent, shape)
                    .heightIn(min = 48.dp)
                    .clickable(enabled = !busy && !on) { asking = true }
                    .padding(horizontal = 14.dp, vertical = 13.dp)
                    .testTag("mode-${mode.wire}-${f.name}"),
            )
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
                        Text("2. The same conversation continues here, with chat and voice.")
                    } else {
                        Text("1. Chats in this app stop for ${f.name}; their history stays here.")
                        Text("2. Remote Control starts and continues the same conversation in the Claude app.")
                    }
                    Text(
                        if (toApp) "Pick each chat's permission mode from the chat. Model and effort stay as set in the Claude app."
                        else "Model, effort and permission mode are set in the Claude app.",
                        color = Deck.dim, fontSize = BodySp,
                    )
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        asking = false
                        if (toApp) a.setMode(ClaudeMode.IN_APP) { onChat(false, false) } else a.setMode(ClaudeMode.REMOTE_CONTROL) {}
                    }, modifier = Modifier.testTag("mode-confirm-${f.name}")) {
                        Text(if (toApp) "Switch to in-app" else "Switch to Remote Control")
                    }
                    if (toApp) {
                        TextButton(onClick = {
                            asking = false
                            a.setMode(ClaudeMode.IN_APP) { onChat(false, true) }
                        }, modifier = Modifier.testTag("mode-new-${f.name}")) { Text("Start a new conversation instead") }
                    }
                    // In the same column: as the dialog's separate dismiss button it overlapped the long label above.
                    TextButton(onClick = { asking = false }) { Text("Cancel") }
                }
            },
        )
    }
}

/** New or cloned folder: the form behind the Folders page's +. */
@Composable
internal fun NewFolderDialog(state: ClaudeHostUiState, onCreate: (value: String, clone: Boolean) -> Unit, onDismiss: () -> Unit) {
    var clone by rememberSaveable { mutableStateOf(true) }
    var value by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("claude-new-dialog"),
        title = { Text("New folder") },
        text = {
            Column {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(true to "Clone repo", false to "New folder").forEachIndexed { i, (isClone, label) ->
                        SegmentedButton(
                            selected = clone == isClone,
                            onClick = { clone = isClone },
                            shape = SegmentedButtonDefaults.itemShape(i, 2),
                            modifier = Modifier.heightIn(min = 48.dp).testTag(if (isClone) "claude-kind-clone" else "claude-kind-new"),
                        ) { Text(label, fontSize = BodySp, maxLines = 1) }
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
                    textStyle = TextStyle(fontFamily = Deck.mono, fontSize = 16.sp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("claude-create-input"),
                )
                Text(
                    if (clone) "GitHub owner/repo, or its https:// or git@ URL. Cloned into ~/repos over the PC's SSH key."
                    else "Letters, numbers, - _ . : creates ~/repos/<name> with git init.",
                    color = Deck.dim, fontSize = BodySp, modifier = Modifier.padding(top = 4.dp),
                )
                state.createError?.let {
                    Text("ERR: $it", color = Deck.downText, fontFamily = Deck.mono, fontSize = BodySp,
                        modifier = Modifier.padding(top = 8.dp).testTag("claude-create-output"))
                }
                state.createOutput?.let {
                    Text(it, color = Deck.okText, fontFamily = Deck.mono, fontSize = BodySp,
                        modifier = Modifier.padding(top = 8.dp).testTag("claude-create-output"))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onCreate(value, clone) },
                enabled = value.isNotBlank() && !state.creating,
                modifier = Modifier.heightIn(min = 48.dp).testTag("claude-create"),
            ) { Text(if (state.creating) (if (clone) "Cloning…" else "Creating…") else if (clone) "Clone" else "Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-new-close")) { Text("Close") } },
    )
}
