package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.ContextMenuDataProvider
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ChatCopy
import com.lilayam.dellservertools.core.claude.ChatFile
import com.lilayam.dellservertools.core.claude.ChatItem
import com.lilayam.dellservertools.core.claude.ChatSendFailure
import com.lilayam.dellservertools.core.claude.LongMessage
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ChatTime
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.Reactions
import com.lilayam.dellservertools.core.claude.SpokenText
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * In-app chat with Claude in one folder of a Linux PC (the Android ClaudeChatScreen): typed, or spoken in speak mode
 * ([speak]) with Windows' own speech recognition and voice. Model and effort stay with the Claude app.
 */
@Composable
fun ClaudeChatScreen(
    services: Services,
    profile: ServerProfile,
    folder: String,
    target: ChatTarget,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    /** Picks files to attach; the real one is the system file dialog, tests hand files in. */
    pickFiles: () -> List<File> = ::pickFilesWithDialog,
    /** Hands a downloaded file to the system; tests record it instead. */
    openFile: (File) -> Unit = ::openDownloaded,
    speak: Boolean = false,
    /** Speak mode's engines; tests hand in scripted ones. */
    speech: (() -> Pair<com.lilayam.dellservertools.core.voice.SpeechIn, com.lilayam.dellservertools.core.voice.SpeechOut>)? = null,
) {
    val client = remember(profile) { ClaudeAccess.client(services, profile) }
    if (client == null) {
        onEdit()
        return
    }
    val scope = rememberControllerScope()
    val dataDir = services.dataDir ?: File(System.getProperty("java.io.tmpdir"), "DellServerTools")
    val controller = remember(profile.id) {
        if (speech != null) ClaudeChatController(scope, dataDir, speech) else ClaudeChatController(scope, dataDir)
    }
    DisposableEffect(controller, folder, target) {
        controller.open(client, folder, target, speak)
        onDispose { controller.close() }
    }
    ClaudeChatContent(profile, folder, controller, onBack, pickFiles, openFile)
}

@Composable
internal fun ClaudeChatContent(
    profile: ServerProfile,
    folder: String,
    controller: ClaudeChatController,
    onBack: () -> Unit,
    pickFiles: () -> List<File>,
    openFile: (File) -> Unit,
) {
    val state by controller.state.collectAsState()
    val sessions by controller.sessions.state.collectAsState()
    // Moved to Remote Control: back to the PC, whose card now shows Remote Control on this conversation.
    LaunchedEffect(state.movedToRemoteControl) { if (state.movedToRemoteControl) onBack() }
    val online = state.sync.connected
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
            Column(Modifier.weight(1f)) {
                Text(state.chat?.title?.ifBlank { null }?.let { "${ClaudeAssistant.title(folder)} · $it" } ?: ClaudeAssistant.title(folder), style = MaterialTheme.typography.titleLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${state.host.ifBlank { profile.displayName }} · " + when {
                        state.connecting -> "Starting"
                        state.error != null -> "Offline"
                        state.sync.view.openPermission != null -> "Needs you"
                        online -> "Online"
                        state.sync.reconnecting -> "Reconnecting"
                        else -> "Connecting"
                    },
                    style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("chat-status"),
                )
            }
            if (!state.speaking) {
                OutlinedButton(onClick = controller::startSpeaking, modifier = Modifier.testTag("chat-speak")) { Text("Speak") }
            }
            if (state.hasSessions) OutlinedButton(onClick = controller::showSessions, modifier = Modifier.testTag("chat-sessions")) { Text("Sessions") }
            if (state.chat != null) {
                if (state.canPickMode) ModePicker(state, controller)
                OutlinedButton(onClick = controller::newChat, modifier = Modifier.testTag("chat-new")) { Text("New") }
                val canRename = state.canRename && state.chat?.session != null
                val canMove = state.canMoveToRemoteControl && state.chat?.session != null
                if (canRename || canMove) {
                    Box {
                        var menu by remember { mutableStateOf(false) }
                        OutlinedButton(onClick = { menu = true }, modifier = Modifier.testTag("chat-more")) { Text("More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (canRename) {
                                DropdownMenuItem(text = { Text("Rename session") }, onClick = { menu = false; controller.askRename() },
                                    modifier = Modifier.testTag("chat-rename"))
                            }
                            if (canMove) {
                                DropdownMenuItem(text = { Text("Move to Remote Control") }, enabled = state.chat?.busy != true,
                                    onClick = { menu = false; controller.askMoveToRemoteControl() }, modifier = Modifier.testTag("chat-move-rc"))
                            }
                        }
                    }
                }
            }
        }
        state.message?.let {
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(it, modifier = Modifier.weight(1f).testTag("chat-message"))
                TextButton(onClick = controller::clearMessage) { Text("OK") }
            }
        }
        when {
            state.chat == null -> Connecting(state, controller)
            state.speaking -> SpeakPanel(state, folder, controller)
            else -> ChatPanel(state, controller, pickFiles, openFile)
        }
    }
    if (sessions.open) {
        SessionsDialog(sessions, state.chat?.id, onOpen = controller::openSession, onNew = controller::startNewChat,
            onArchive = controller.sessions::archive,
            onArchiveStoppingRemoteControl = { controller.sessions.archive(it, true, stopRemoteControl = true) },
            onKeepRemoteControl = controller.sessions::keepRemoteControl, onShowArchived = controller.sessions::showArchived, onDismiss = controller.sessions::hide,
            canMove = state.canMoveToRemoteControl, onMove = controller::moveToRemoteControl,
            canRename = state.canRename, onRename = controller::rename)
    }
    if (state.confirmRename) RenameSessionDialog(state.chat?.title.orEmpty(), onSave = controller::rename, onDismiss = controller::cancelRename)
    if (state.confirmMove) {
        MoveToRemoteControlDialog(state.chat?.title?.ifBlank { null } ?: "This conversation",
            onConfirm = controller::moveToRemoteControl, onDismiss = controller::cancelMoveToRemoteControl)
    }
    if (state.confirmNew) {
        AlertDialog(
            onDismissRequest = controller::cancelNewChat,
            modifier = Modifier.testTag("new-confirm"),
            title = { Text("Start a new session?") },
            text = {
                Text(if (state.hasSessions) "This conversation stays saved on the PC and keeps going if Claude is working. " +
                    "Switch back to it any time from Sessions."
                else "This conversation stays saved on the PC, but this PC's agent can't reopen it from the app yet. " +
                    "Update the agent to switch between sessions.")
            },
            confirmButton = { TextButton(onClick = controller::startNewChat, modifier = Modifier.testTag("new-confirm-yes")) { Text("New session") } },
            dismissButton = { TextButton(onClick = controller::cancelNewChat, modifier = Modifier.testTag("new-confirm-no")) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Connecting(state: ClaudeChatUiState, controller: ClaudeChatController) {
    Column(Modifier.fillMaxSize().padding(20.dp).testTag("chat-connecting"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Bringing Claude up", fontWeight = FontWeight.Bold, fontSize = 22.sp)
        state.steps.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                    when {
                        s.done -> Text("✓", color = DeckColors.ok, fontWeight = FontWeight.Bold)
                        s.failed -> Text("✕", color = DeckColors.bad, fontWeight = FontWeight.Bold)
                        else -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                }
                Text(s.label, modifier = Modifier.padding(start = 10.dp))
            }
        }
        state.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.testTag("chat-error"))
            if (state.takeOverOffer != null) {
                Button(onClick = controller::takeOver, modifier = Modifier.testTag("chat-take-over")) { Text("Move it into the app (stops Remote Control)") }
                OutlinedButton(onClick = controller::showSessions, modifier = Modifier.testTag("chat-open-sessions")) { Text("Open another session") }
            } else {
                Button(onClick = controller::retryConnect, modifier = Modifier.testTag("chat-retry")) { Text("Try again") }
            }
        }
        Text("Model, effort and permission mode stay as set in the Claude app.", fontSize = 12.sp)
    }
}

@Composable
internal fun ChatPanel(state: ClaudeChatUiState, controller: ClaudeChatController, pickFiles: () -> List<File>, openFile: (File) -> Unit) {
    val view = state.sync.view
    val list = rememberLazyListState()
    LaunchedEffect(view.items.size, view.items.lastOrNull()) {
        // Not scrollToItem: that lays the list out on the spot, which crashes Compose ("pending composition has not been
        // applied") when the effect runs before the frame's changes are all applied, as Compose Desktop's UI tests do.
        if (view.items.isNotEmpty()) list.requestScrollToItem(view.items.lastIndex)
    }
    Row(Modifier.fillMaxSize()) {
    Column(Modifier.weight(1f).fillMaxHeight()) {
        if (state.sync.reconnecting) {
            Text("Reconnecting… messages you send are kept and delivered when the PC answers.", fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().background(Color(0x33B26A00)).padding(horizontal = 16.dp, vertical = 6.dp).testTag("chat-offline"))
        }
        LazyColumn(state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("chat-list")) {
            if (view.items.isEmpty()) {
                item {
                    Text(if (state.chat?.continued == true) "This continues the folder's last conversation. Type what's next."
                    else ClaudeAssistant.emptyHint(state.folder) ?: "A new conversation. Type what you need.", modifier = Modifier.testTag("chat-empty"))
                }
            }
            items(view.items, key = { it.key }) { item ->
                when (item) {
                    is ChatItem.Message -> UserBubble(item, controller)
                    is ChatItem.Reply -> ReplyBlock(item, if (state.canReact) controller::react else null)
                    is ChatItem.Reacted -> Text(item.text, fontSize = 12.sp, textAlign = TextAlign.End, modifier = Modifier.fillMaxWidth().testTag("msg-reacted"))
                    is ChatItem.Tools -> ToolsLine(item, controller::openHelperLog)
                    is ChatItem.Permission -> PermissionCard(item, controller)
                    is ChatItem.SharedFile -> FileCard(item.file, item.caption, state.downloads[item.file.fileId]) { controller.download(item.file, openFile) }
                    is ChatItem.ModeChange -> Text(item.text, fontSize = 12.sp, fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center,
                        color = if (item.requested != null) DeckColors.warn else Color.Unspecified, modifier = Modifier.fillMaxWidth().testTag("chat-mode-change"))
                    is ChatItem.Compacted -> Text(item.text, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().testTag("chat-compacted"))
                    is ChatItem.Ended -> Text(
                        if (item.interrupted) "Stopped." else "Claude couldn't finish: ${item.error ?: "unknown error"}",
                        color = if (item.interrupted) Color.Unspecified else MaterialTheme.colorScheme.error, fontSize = 13.sp,
                        modifier = Modifier.testTag("chat-ended"),
                    )
                }
            }
            if (view.busy && view.items.lastOrNull() !is ChatItem.Reply) {
                item(key = "writing") { Text("Claude is working…", fontStyle = FontStyle.Italic, fontSize = 13.sp, modifier = Modifier.testTag("chat-working")) }
            }
        }
        Composer(state, controller, view.busy, pickFiles)
    }
        if (view.helpers.isNotEmpty()) HelpersRail(view.helpers, state.helperNow, controller::openHelperLog)
    }
    val helperLog by controller.helperLog.state.collectAsState()
    helperLog?.let { HelperLogDialog(it, state.helperNow, controller::closeHelperLog) }
}

@Composable
private fun UserBubble(m: ChatItem.Message, controller: ClaudeChatController) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (m.voice) Text("SPOKEN", fontFamily = FontFamily.Monospace, fontSize = 10.sp)
        CopyableMessage(ChatCopy.text(m)) {
            Column(
                Modifier.widthIn(max = 560.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(6.dp))
                    .padding(12.dp).testTag("msg-user"),
            ) {
                m.files.forEach { f -> Text("📎 ${f.name} · ${size(f.size)}", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                if (m.text.isNotBlank()) {
                    val folded = remember(m.text) { LongMessage.preview(m.text) }
                    var expanded by remember(m.key) { mutableStateOf(false) }
                    Text(if (folded == null || expanded) m.text else folded)
                    if (folded != null) {
                        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("msg-expand")) {
                            Text(if (expanded) "Show less" else LongMessage.showAllLabel(m.text))
                        }
                    }
                }
            }
        }
        MessageTime(m.time, m.key)
        when {
            m.failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                // weight(fill = false): a long reason wraps instead of squeezing the buttons into one letter per line.
                Column(Modifier.weight(1f, fill = false).padding(end = 8.dp)) {
                    Text("Not sent", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    m.failReason?.let { Text(it, fontSize = 12.sp, modifier = Modifier.testTag("msg-fail-reason")) }
                }
                if (ChatSendFailure.retryable(m.failReason)) {
                    TextButton(onClick = { controller.retry(m.key.removePrefix("o")) }, modifier = Modifier.testTag("msg-retry")) { Text("Retry") }
                }
                TextButton(onClick = { controller.discard(m.key.removePrefix("o")) }, modifier = Modifier.testTag("msg-discard")) { Text("Discard") }
            }
            m.pending -> Text("Sending…", fontSize = 11.sp, modifier = Modifier.testTag("msg-pending"))
        }
    }
}

/**
 * A message whose text can be selected with the mouse (Ctrl+C and the right-click menu's Copy copy the selection); the
 * right-click menu also has "Copy message" for the whole [copy]. Without [copy] (the reply still being written) it is
 * shown as it is.
 */
@Composable
private fun CopyableMessage(copy: String?, content: @Composable () -> Unit) {
    if (copy == null) return content()
    val clipboard = LocalClipboardManager.current
    ContextMenuDataProvider(items = { listOf(ContextMenuItem("Copy message") { clipboard.setText(AnnotatedString(copy)) }) }) {
        SelectionContainer(Modifier.testTag("msg-selectable")) { content() }
    }
}

@Composable
private fun MessageTime(time: Double, key: String) {
    val label = ChatTime.label(time, Instant.now(), ZoneId.systemDefault(), is24h = true) ?: return
    Text(label, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp).testTag("chat-time-$key"))
}

private val REACTION_TAGS = listOf("thumbs-up", "heart", "check", "laugh", "pray", "rocket", "thumbs-down")

fun reactionTag(emoji: String) = "react-" + REACTION_TAGS[Reactions.ALL.indexOf(emoji).coerceAtLeast(0)]

/** Claude's reply; with [react], a "React" link under it offers the reaction emoji (long-press on the phone). */
@Composable
private fun ReplyBlock(r: ChatItem.Reply, react: ((ChatItem.Reply, String) -> Unit)?) {
    var open by remember(r.key) { mutableStateOf(false) }
    var picking by remember(r.key) { mutableStateOf(false) }
    val reactable = react != null && r.seq != null
    Column(Modifier.fillMaxWidth()) {
        CopyableMessage(ChatCopy.text(r)) {
            Column(Modifier.fillMaxWidth().testTag(if (r.key == "partial") "msg-partial" else "msg-claude")) {
                if (r.voice && r.spoken != null) {
                    Text("SAID OUT LOUD", fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                    Text("“${r.spoken}”", fontSize = 16.sp, modifier = Modifier.padding(top = 2.dp).testTag("msg-spoken"))
                    val details = SpokenText.details(r.text)
                    if (details.isNotBlank()) {
                        Text(if (open) "▾ Full answer" else "▸ Full answer", fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp).clickable { open = !open }.testTag("msg-full-toggle"))
                        if (open) ReplyMarkdown(details)
                    }
                } else {
                    ReplyMarkdown(r.text)
                    if (r.key == "partial") Text("Claude is writing…", fontStyle = FontStyle.Italic, fontSize = 12.sp)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            MessageTime(r.time, r.key)
            if (reactable) {
                Text(if (picking) "Close" else "React", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp,
                    modifier = Modifier.padding(start = 10.dp, top = 2.dp).clickable { picking = !picking }.testTag("msg-react-${r.key}"))
            }
        }
        if (reactable && picking) {
            Row(Modifier.padding(top = 6.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(20.dp)).padding(horizontal = 6.dp)
                .testTag("msg-react-row"), verticalAlignment = Alignment.CenterVertically) {
                Reactions.ALL.forEach { emoji ->
                    val chosen = emoji == r.reaction
                    Text(emoji, fontSize = 20.sp, modifier = Modifier
                        .then(if (chosen) Modifier.background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(16.dp)) else Modifier)
                        .clickable { picking = false; react?.invoke(r, emoji) }
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .testTag(reactionTag(emoji)))
                }
            }
        }
        r.reaction?.let { emoji ->
            Text(emoji, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                .then(if (reactable) Modifier.clickable { picking = !picking } else Modifier)
                .padding(horizontal = 8.dp, vertical = 2.dp).testTag("msg-reaction"))
        }
    }
}

@Composable
private fun ToolsLine(t: ChatItem.Tools, onOpenHelper: (String) -> Unit) {
    var open by remember(t.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(3.dp))
        .clickable { open = !open }.padding(horizontal = 12.dp, vertical = 8.dp).testTag("msg-tools")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (t.running) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
            Text((if (open) "▾ " else "▸ ") + t.summary, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                modifier = Modifier.padding(start = if (t.running) 8.dp else 0.dp))
        }
        if (open) {
            t.tools.forEach { tool ->
                Text((if (tool.error) "✕ " else if (tool.done) "✓ " else "… ") + tool.summary,
                    color = if (tool.error) MaterialTheme.colorScheme.error else Color.Unspecified, fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                // An agent Claude started: its own log, the same one the helpers rail opens.
                tool.helper?.let { id ->
                    Text("Open its log ›", color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                        modifier = Modifier.padding(start = 16.dp, top = 2.dp).clickable { onOpenHelper(id) }.testTag("tool-open-log"))
                }
            }
        }
    }
}

internal fun permissionTitle(tool: String) = when (tool) {
    "Bash" -> "Run a command"
    "Edit", "Write", "MultiEdit", "NotebookEdit" -> "Change a file"
    "WebFetch" -> "Open a web page"
    "WebSearch" -> "Search the web"
    else -> "Use $tool"
}

@Composable
private fun PermissionCard(p: ChatItem.Permission, controller: ClaudeChatController) {
    Column(Modifier.fillMaxWidth().border(1.dp, if (p.open) DeckColors.warn else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp))
        .padding(12.dp).testTag("permission-${p.id}")) {
        Text("PERMISSION NEEDED", color = DeckColors.warn, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        Text(permissionTitle(p.tool), fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        Text(p.summary.substringAfter(": ", p.summary), fontFamily = FontFamily.Monospace, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(3.dp)).padding(8.dp))
        if (p.open) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = { controller.answer(p.id, true) }, modifier = Modifier.testTag("permission-allow")) { Text("Allow once") }
                OutlinedButton(onClick = { controller.answer(p.id, false) }, modifier = Modifier.testTag("permission-deny")) { Text("Deny") }
            }
        } else {
            Text(when {
                p.answer == true -> "Allowed once"
                p.auto -> "Denied (stopped)"
                else -> "Denied"
            }, color = if (p.answer == true) DeckColors.ok else Color.Unspecified, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp).testTag("permission-answer"))
        }
    }
}

@Composable
private fun FileCard(file: ChatFile, caption: String, downloaded: Long?, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)).padding(12.dp)
        .testTag("file-${file.name}"), verticalAlignment = Alignment.CenterVertically) {
        Text(file.name.substringAfterLast('.', "file").take(4).uppercase(), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(file.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOf(caption, size(file.size)).filter { it.isNotBlank() }.joinToString(" · "), fontSize = 12.sp)
            if (downloaded != null && file.size > 0) LinearProgressIndicator(progress = { downloaded.toFloat() / file.size }, Modifier.fillMaxWidth().padding(top = 4.dp))
        }
        OutlinedButton(onClick = onOpen, enabled = downloaded == null, modifier = Modifier.testTag("file-open-${file.name}")) { Text("Open") }
    }
}

@Composable
private fun Composer(state: ClaudeChatUiState, controller: ClaudeChatController, busy: Boolean, pickFiles: () -> List<File>) {
    var text by remember { mutableStateOf("") }
    val send = { controller.send(text); text = "" }
    val canSend = text.isNotBlank() || state.attachments.any { it.done }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        state.attachments.forEach { a ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("attachment-${a.name}")) {
                Text("📎 ${a.name}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(when {
                    a.error != null -> "failed"
                    a.done -> size(a.size)
                    a.size > 0 -> "${(100 * a.sent / a.size)}%"
                    else -> "…"
                }, color = if (a.error != null) MaterialTheme.colorScheme.error else Color.Unspecified, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    modifier = Modifier.testTag("attachment-status-${a.name}"))
                TextButton(onClick = { controller.removeAttachment(a.key) }, modifier = Modifier.testTag("attachment-remove-${a.name}")) { Text("Remove") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { pickFiles().forEach(controller::attach) }, modifier = Modifier.testTag("chat-attach")) { Text("Attach") }
            OutlinedTextField(
                value = text, onValueChange = { text = it }, placeholder = { Text("Message (Ctrl+Enter sends)") }, maxLines = 6,
                modifier = Modifier.weight(1f).testTag("chat-input").onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && it.key == Key.Enter && it.isCtrlPressed) {
                        if (canSend) send()
                        true
                    } else false
                },
            )
            if (busy && text.isBlank() && state.attachments.isEmpty()) {
                OutlinedButton(onClick = controller::interrupt, modifier = Modifier.testTag("chat-stop")) { Text("Stop") }
            } else {
                Button(onClick = send, enabled = canSend, modifier = Modifier.testTag("chat-send")) { Text("Send") }
            }
        }
        Text("Files stay on the PC; they're downloaded only when you open them.", fontSize = 10.sp, modifier = Modifier.padding(start = 8.dp, top = 2.dp))
    }
}

private fun size(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

private fun pickFilesWithDialog(): List<File> {
    val dialog = FileDialog(null as Frame?, "Attach files", FileDialog.LOAD).apply { isMultipleMode = true; isVisible = true }
    return dialog.files.orEmpty().toList()
}

/** Opens a downloaded file with its default app when its type is harmless; otherwise only shows its folder. */
private fun openDownloaded(file: File) {
    runCatching {
        val desktop = Desktop.getDesktop()
        desktop.open(if (ChatFiles.safeToOpen(file)) file else file.parentFile)
    }
}

/** The chat's permission mode as a button; clicking it opens "Select mode", like the Claude app's mode sheet. */
@Composable
private fun ModePicker(state: ClaudeChatUiState, controller: ClaudeChatController) {
    var open by remember { mutableStateOf(false) }
    val mode = state.mode
    OutlinedButton(onClick = { open = true }, modifier = Modifier.testTag("chat-mode")) {
        Text(mode.label + if (state.pendingMode != null) " ..." else " \u25BE", fontFamily = FontFamily.Monospace)
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            modifier = Modifier.testTag("mode-sheet"),
            title = { Text("Select mode") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("How Claude asks before it acts in this chat. You can change it at any time, even mid-turn.", fontSize = 13.sp)
                    com.lilayam.dellservertools.core.claude.PermissionMode.entries.forEach { m ->
                        val selected = m == mode
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .border(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
                                .clickable { open = false; controller.setPermissionMode(m) }
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .testTag("mode-option-${m.wire}"),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(m.label, fontWeight = FontWeight.SemiBold)
                                Text(m.description, fontSize = 13.sp)
                            }
                            if (selected) Text("\u2713", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        )
    }
}
