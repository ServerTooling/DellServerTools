package com.lilayam.dellservertools.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.ui.graphics.vector.ImageVector
import com.lilayam.dellservertools.core.claude.PermissionMode
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ChatCopy
import com.lilayam.dellservertools.core.claude.ChatFile
import com.lilayam.dellservertools.core.claude.ChatItem
import com.lilayam.dellservertools.core.claude.ChatSendFailure
import com.lilayam.dellservertools.core.claude.LongMessage
import com.lilayam.dellservertools.core.claude.ChatTime
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.Reactions
import com.lilayam.dellservertools.core.claude.SpokenText
import com.lilayam.dellservertools.core.voice.MicMode
import com.lilayam.dellservertools.core.voice.VoiceInput
import com.lilayam.dellservertools.core.voice.VoicePhase
import com.lilayam.dellservertools.core.voice.VoiceState
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.StatusBadge
import com.lilayam.dellservertools.ui.theme.Tone
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** In-app chat with Claude in one folder of a Linux PC, typed or spoken (speak mode). */
@Composable
fun ClaudeChatScreen(profile: ServerProfile, screen: Screen.ClaudeChat, vms: AppViewModels) {
    val vm = vms.chat
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(profile.id, screen.folder, screen.target) {
        val client = vms.servers.claudeClient(profile)
        if (client == null) vms.servers.edit(profile) else vm.open(client, screen.folder, screen.speak, screen.target)
    }
    val sessions by vm.sessions.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.message) {
        state.message?.let {
            vms.servers.showMessage(it)
            vm.clearMessage()
        }
    }
    // Moved to Remote Control: back to the PC, whose card now shows Remote Control on this conversation.
    LaunchedEffect(state.movedToRemoteControl) {
        if (state.movedToRemoteControl) {
            vms.servers.showMessage("Remote Control continues this conversation: open it in the Claude app.")
            vm.leftAfterMove()
            vms.claude.reload()
            vms.servers.back()
        }
    }
    // Leaving the screen ends speak mode (mic off, service stopped); the chat keeps running on the PC.
    DisposableEffect(Unit) { onDispose { vm.stopSpeaking() } }

    // Speak mode starts only once the mic is allowed: the view model waits in needsMic, this asks, then answers it.
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        vm.micAnswered(granted[Manifest.permission.RECORD_AUDIO] == true)
    }
    LaunchedEffect(state.needsMic) {
        if (!state.needsMic) return@LaunchedEffect
        val fake = ClaudeChatViewModel.askMicForTests
        if (fake != null) {
            vm.micAnswered(fake())
            return@LaunchedEffect
        }
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        // No activity to show the dialog (it can't happen in the app, but never crash over it): stay in typing.
        runCatching { micPermission.launch(perms.toTypedArray()) }.onFailure { vm.micAnswered(false) }
    }

    val c = Blueprint.colors
    val online = state.sync.connected
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            title = ClaudeAssistant.title(screen.folder),
            eyebrow = "${state.host.ifBlank { profile.displayName }} · " + when {
                state.connecting -> "Starting"
                state.error != null -> "Offline"
                state.sync.view.openPermission != null -> "Needs you"
                online -> "Online"
                state.sync.reconnecting -> "Reconnecting"
                else -> "Connecting"
            },
            onBack = { vms.servers.back() },
        ) {
            if (state.hasSessions) {
                IconButton(onClick = vm::showSessions, modifier = Modifier.testTag("chat-sessions")) {
                    Icon(Icons.AutoMirrored.Filled.List, "Sessions")
                }
            }
            if (state.chat != null) {
                IconButton(onClick = vm::newChat, modifier = Modifier.testTag("chat-new")) { Icon(Icons.Filled.Add, "New session") }
                if (state.speaking) {
                    IconButton(onClick = vm::stopSpeaking, modifier = Modifier.testTag("chat-type")) { Icon(Icons.Filled.Keyboard, "Type instead") }
                } else {
                    IconButton(onClick = vm::startSpeaking, modifier = Modifier.testTag("chat-speak")) { Icon(Icons.Filled.Mic, "Speak") }
                }
                // Rename and Move to Remote Control share a menu, so the folder name keeps its room in the header.
                val canRename = state.canRename && state.chat?.session != null
                val canMove = state.canMoveToRemoteControl && state.chat?.session != null
                val hasHelpers = state.sync.view.helpers.isNotEmpty()
                if (canRename || canMove || hasHelpers) {
                    Box {
                        var menu by remember { mutableStateOf(false) }
                        IconButton(onClick = { menu = true }, modifier = Modifier.testTag("chat-more")) {
                            Icon(Icons.Filled.MoreVert, "More")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (hasHelpers) {
                                val n = state.sync.view.helpers.count { it.running }
                                DropdownMenuItem(
                                    text = { Text(if (n > 0) "Helpers · $n running" else "Helpers") },
                                    leadingIcon = { Icon(Icons.Outlined.Groups, null) },
                                    onClick = { menu = false; vm.showHelpers() },
                                    modifier = Modifier.testTag("chat-helpers"),
                                )
                            }
                            if (canRename) {
                                DropdownMenuItem(
                                    text = { Text("Rename session") },
                                    leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                                    onClick = { menu = false; vm.askRename() },
                                    modifier = Modifier.testTag("chat-rename"),
                                )
                            }
                            if (canMove) {
                                DropdownMenuItem(
                                    text = { Text("Move to Remote Control") },
                                    leadingIcon = { Icon(Icons.Outlined.SettingsRemote, null) },
                                    enabled = state.chat?.busy != true,
                                    onClick = { menu = false; vm.askMoveToRemoteControl() },
                                    modifier = Modifier.testTag("chat-move-rc"),
                                )
                            }
                        }
                    }
                }
            }
        }
        when {
            state.chat == null -> Connecting(state, vm)
            state.speaking -> SpeakPanel(state, ClaudeAssistant.title(screen.folder), state.host, state.voice, state.needsMic, vm)
            else -> ChatPanel(state, vm, context)
        }
    }
    if (sessions.open) {
        SessionsSheet(sessions, state.chat?.id, onOpen = vm::openSession, onNew = vm::startNewChat,
            onArchive = vm.sessions::archive,
            onArchiveStoppingRemoteControl = { vm.sessions.archive(it, true, stopRemoteControl = true) },
            onKeepRemoteControl = vm.sessions::keepRemoteControl, onShowArchived = vm.sessions::showArchived, onDismiss = vm.sessions::hide,
            canMove = state.canMoveToRemoteControl, onMove = vm::moveToRemoteControl,
            canRename = state.canRename, onRename = vm::rename)
    }
    if (state.helpersOpen) {
        HelpersSheet(state.sync.view.helpers, onOpenLog = vm::openHelperLog, onDismiss = vm::hideHelpers)
    }
    val helperLog by vm.helperLog.state.collectAsStateWithLifecycle()
    helperLog?.let { HelperLogSheet(it, onDismiss = vm::closeHelperLog) }
    if (state.confirmRename) {
        RenameSessionDialog(state.chat?.title.orEmpty(), onSave = vm::rename, onDismiss = vm::cancelRename)
    }
    if (state.confirmMove) {
        MoveToRemoteControlDialog(state.chat?.title?.ifBlank { null } ?: "This conversation",
            onConfirm = vm::moveToRemoteControl, onDismiss = vm::cancelMoveToRemoteControl)
    }
    if (state.confirmNew) {
        AlertDialog(
            onDismissRequest = vm::cancelNewChat,
            modifier = Modifier.testTag("new-confirm"),
            title = { Text("Start a new session?") },
            text = {
                Text(if (state.hasSessions) "This conversation stays saved on the PC and keeps going if Claude is working. " +
                    "Switch back to it any time from Sessions."
                else "This conversation stays saved on the PC, but this PC's agent can't reopen it from the app yet. " +
                    "Update the agent to switch between sessions.")
            },
            confirmButton = { TextButton(onClick = vm::startNewChat, modifier = Modifier.testTag("new-confirm-yes")) { Text("New session") } },
            dismissButton = { TextButton(onClick = vm::cancelNewChat, modifier = Modifier.testTag("new-confirm-no")) { Text("Cancel") } },
        )
    }
}

// ---------------------------------------------------------------------- connecting

@Composable
private fun Connecting(state: ClaudeChatUiState, vm: ClaudeChatViewModel) {
    val c = Blueprint.colors
    Column(Modifier.fillMaxSize().padding(20.dp).testTag("chat-connecting"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Bringing Claude up", fontFamily = BlueprintFonts.sans, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = c.text)
        state.steps.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                    when {
                        s.done -> Text("✓", color = c.okText, fontWeight = FontWeight.Bold)
                        s.failed -> Text("✕", color = c.badText, fontWeight = FontWeight.Bold)
                        else -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.accentText)
                    }
                }
                Text(s.label, color = c.text, modifier = Modifier.padding(start = 10.dp))
            }
        }
        state.error?.let {
            Text(it, color = c.badText, fontFamily = BlueprintFonts.mono, fontSize = 13.sp, modifier = Modifier.testTag("chat-error"))
            if (state.takeOverOffer != null) {
                Button(onClick = vm::takeOver, modifier = Modifier.testTag("chat-take-over")) {
                    Text("Move it into the app (stops Remote Control)")
                }
                OutlinedButton(onClick = vm::showSessions, modifier = Modifier.testTag("chat-open-sessions")) { Text("Open another session") }
            } else {
                Button(onClick = vm::retryConnect, modifier = Modifier.testTag("chat-retry")) { Text("Try again") }
            }
        }
        Text("Model, effort and permission mode stay as set in the Claude app.", color = c.muted, fontSize = 12.sp)
    }
}

// ---------------------------------------------------------------------- chat

@Composable
private fun ChatPanel(state: ClaudeChatUiState, vm: ClaudeChatViewModel, context: Context) {
    val c = Blueprint.colors
    val view = state.sync.view
    val list = rememberLazyListState()
    LaunchedEffect(view.items.size, view.items.lastOrNull()) {
        if (view.items.isNotEmpty()) list.animateScrollToItem(view.items.lastIndex)
    }
    val selection = remember { TextSelection() }
    Column(
        Modifier
            .fillMaxSize()
            .imePadding()
            .onGloballyPositioned { selection.panel = it }
            // Sees every touch first, without taking it: one outside the selectable message switches it back.
            .pointerInput(selection) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (selection.key != null && !selection.inside(down.position)) selection.key = null
                }
            },
    ) {
        if (state.sync.reconnecting) {
            Text(
                "Reconnecting… messages you send are kept and delivered when the PC answers.",
                color = c.warnText, fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().background(c.warnBg).padding(horizontal = 16.dp, vertical = 6.dp).testTag("chat-offline"),
            )
        }
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("chat-list"),
        ) {
            if (view.items.isEmpty()) {
                item {
                    Text(
                        if (state.chat?.continued == true) "This continues the folder's last conversation. Say or type what's next."
                        else ClaudeAssistant.emptyHint(state.folder) ?: "A new conversation. Say or type what you need.",
                        color = c.muted, modifier = Modifier.testTag("chat-empty"),
                    )
                }
            }
            items(view.items, key = { it.key }) { item ->
                when (item) {
                    is ChatItem.Message -> UserBubble(item, vm, selection)
                    is ChatItem.Reply -> ReplyBlock(item, if (state.canReact) vm::react else null, selection)
                    is ChatItem.Reacted -> Text(
                        item.text, color = c.muted, fontSize = 12.sp, textAlign = TextAlign.End,
                        modifier = Modifier.fillMaxWidth().testTag("msg-reacted"),
                    )
                    is ChatItem.Tools -> ToolsLine(item, vm::openHelperLog)
                    is ChatItem.Permission -> PermissionCard(item, vm)
                    is ChatItem.SharedFile -> FileCard(item.file, item.caption, state.downloads[item.file.fileId]) {
                        vm.download(item.file) { f -> openFile(context, f, item.file.mime) }
                    }
                    is ChatItem.ModeChange -> Text(
                        item.text, color = if (item.requested != null) c.warnText else c.muted, fontSize = 12.sp,
                        fontFamily = BlueprintFonts.mono, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().testTag("chat-mode-change"),
                    )
                    is ChatItem.Compacted -> Text(
                        item.text, color = c.muted, fontSize = 12.sp, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().testTag("chat-compacted"),
                    )
                    is ChatItem.Ended -> Text(
                        if (item.interrupted) "Stopped." else "Claude couldn't finish: ${item.error ?: "unknown error"}",
                        color = if (item.interrupted) c.muted else c.badText, fontSize = 13.sp,
                        modifier = Modifier.testTag("chat-ended"),
                    )
                }
            }
            if (view.busy && view.items.lastOrNull() !is ChatItem.Reply) {
                item(key = "writing") {
                    Text("Claude is working…", color = c.muted, fontStyle = FontStyle.Italic, fontSize = 13.sp,
                        modifier = Modifier.testTag("chat-working"))
                }
            }
        }
        HelperStrip(view.helpers, vm::showHelpers)
        Composer(state, vm, view.busy)
    }
}

@Composable
private fun UserBubble(m: ChatItem.Message, vm: ClaudeChatViewModel, selection: TextSelection) {
    val c = Blueprint.colors
    val actions = rememberMessageActions(m.key, ChatCopy.text(m), selection)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (m.voice) Text("SPOKEN", color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 10.sp)
        Column(
            Modifier
                .widthIn(max = 320.dp)
                .background(c.accent.copy(alpha = 0.22f), RoundedCornerShape(6.dp))
                .border(1.dp, c.accent.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                .then(actions.modifier)
                .padding(12.dp)
                .testTag("msg-user"),
        ) {
            m.files.forEach { f -> Text("📎 ${f.name} · ${size(f.size)}", color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp) }
            if (m.text.isNotBlank()) {
                val folded = remember(m.text) { LongMessage.preview(m.text) }
                var expanded by rememberSaveable(m.key) { mutableStateOf(false) }
                Selectable(actions.selecting) { Text(if (folded == null || expanded) m.text else folded, color = c.text) }
                if (folded != null) {
                    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("msg-expand")) {
                        Text(if (expanded) "Show less" else LongMessage.showAllLabel(m.text))
                    }
                }
            }
        }
        MessageTime(m.time, m.key)
        MessageActionsPanel(actions)
        when {
            m.failed -> Row {
                // weight(fill = false): a long reason wraps instead of squeezing the buttons into one letter per line.
                Column(Modifier.weight(1f, fill = false).padding(top = 12.dp, end = 8.dp)) {
                    Text("Not sent", color = c.badText, fontSize = 12.sp)
                    m.failReason?.let { Text(it, color = c.muted, fontSize = 12.sp, modifier = Modifier.testTag("msg-fail-reason")) }
                }
                if (ChatSendFailure.retryable(m.failReason)) {
                    TextButton(onClick = { vm.retry(m.key.removePrefix("o")) }, modifier = Modifier.testTag("msg-retry")) { Text("Retry") }
                }
                TextButton(onClick = { vm.discard(m.key.removePrefix("o")) }, modifier = Modifier.testTag("msg-discard")) { Text("Discard") }
            }
            m.pending -> Text("Sending…", color = c.muted, fontSize = 11.sp, modifier = Modifier.testTag("msg-pending"))
        }
    }
}

/** The muted time under a message ("chat-time-u12" for item u12); nothing when the event carried no time. */
@Composable
private fun MessageTime(time: Double, key: String) {
    val is24h = DateFormat.is24HourFormat(LocalContext.current)
    val label = ChatTime.label(time, Instant.now(), ZoneId.systemDefault(), is24h) ?: return
    Text(
        label, color = Blueprint.colors.muted, fontSize = 11.sp,
        modifier = Modifier.padding(top = 2.dp).testTag("chat-time-$key"),
    )
}

/** testTags of the reaction emoji ("react-thumbs-up" …), in [Reactions.ALL] order. */
private val REACTION_TAGS = listOf("thumbs-up", "heart", "check", "laugh", "pray", "rocket", "thumbs-down")

fun reactionTag(emoji: String) = "react-" + REACTION_TAGS[Reactions.ALL.indexOf(emoji).coerceAtLeast(0)]

/**
 * Claude's reply. Long-pressing it offers Copy and Select text and, with [react], the reaction emoji (like a messaging
 * app); the reply still being written offers nothing.
 */
@Composable
private fun ReplyBlock(r: ChatItem.Reply, react: ((ChatItem.Reply, String) -> Unit)?, selection: TextSelection) {
    val c = Blueprint.colors
    var open by rememberSaveable(r.key) { mutableStateOf(false) }
    val reactable = react != null && r.seq != null
    val actions = rememberMessageActions(r.key, ChatCopy.text(r), selection)
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .then(actions.modifier)
                .testTag(if (r.key == "partial") "msg-partial" else "msg-claude"),
        ) {
            Selectable(actions.selecting) {
                Column {
                    if (r.voice && r.spoken != null) {
                        Text("SAID OUT LOUD", color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 10.sp)
                        Text("“${r.spoken}”", color = c.text, fontSize = 16.sp, modifier = Modifier.padding(top = 2.dp).testTag("msg-spoken"))
                        val details = SpokenText.details(r.text)
                        if (details.isNotBlank()) {
                            Text(
                                if (open) "▾ Full answer" else "▸ Full answer",
                                color = c.accentText, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                                modifier = Modifier.padding(top = 6.dp).clickable { open = !open }.testTag("msg-full-toggle"),
                            )
                            if (open) ReplyMarkdown(details)
                        }
                    } else {
                        ReplyMarkdown(r.text)
                        if (r.key == "partial") Text("Claude is writing…", color = c.muted, fontStyle = FontStyle.Italic, fontSize = 12.sp)
                    }
                }
            }
        }
        MessageTime(r.time, r.key)
        MessageActionsPanel(actions, if (reactable) { { emoji: String -> react?.invoke(r, emoji) } } else null, r.reaction)
        r.reaction?.let { emoji ->
            Text(
                emoji, fontSize = 15.sp,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .border(1.dp, c.line, RoundedCornerShape(12.dp))
                    .then(if (reactable) Modifier.clickable(onClickLabel = "Change reaction") { actions.open = !actions.open } else Modifier)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .semantics { contentDescription = "Reacted $emoji" }
                    .testTag("msg-reaction"),
            )
        }
    }
}

/**
 * The one message whose text is selectable after "Select text" (by item key), and where it and the chat panel sit, so
 * a touch outside it can switch it back.
 */
private class TextSelection {
    var key by mutableStateOf<String?>(null)
    var message: LayoutCoordinates? = null
    var panel: LayoutCoordinates? = null

    /** Whether [position] (in the panel) is on the selectable message. */
    fun inside(position: androidx.compose.ui.geometry.Offset): Boolean {
        val m = message?.takeIf { it.isAttached } ?: return false
        val p = panel?.takeIf { it.isAttached } ?: return false
        return p.localBoundingBoxOf(m, clipBounds = false).contains(position)
    }
}

/** A message's long-press actions: whether they are open, whether its text is selectable, and their handlers. */
private class MessageActions(val key: String, val copy: String?, private val selection: TextSelection) {
    var open by mutableStateOf(false)
    var copied by mutableStateOf(false)
    val selecting: Boolean get() = copy != null && selection.key == key

    fun select() {
        open = false
        selection.key = key
    }

    /** The long-press that opens the actions, and where the selectable message sits; nothing to copy, nothing to do. */
    val modifier: Modifier
        get() = when {
            copy == null -> Modifier
            selecting -> Modifier.onGloballyPositioned { selection.message = it }
            // A plain long-press detector rather than a clickable: the message's text and parts stay their own nodes.
            else -> Modifier
                .pointerInput(key) { detectTapGestures(onLongPress = { open = !open }) }
                .semantics { onLongClick(label = "Message actions") { open = !open; true } }
        }
}

@Composable
private fun rememberMessageActions(key: String, copy: String?, selection: TextSelection): MessageActions {
    val actions = remember(key, copy) { MessageActions(key, copy, selection) }
    // Scrolled away (the list drops the message): its text stops being selectable.
    if (actions.selecting) DisposableEffect(key) { onDispose { if (selection.key == key) selection.key = null } }
    LaunchedEffect(actions.copied) {
        if (actions.copied) {
            kotlinx.coroutines.delay(2_000)
            actions.copied = false
        }
    }
    return actions
}

/** [content] as text the user can select (Android's own handles and Copy menu) while [on]. */
@Composable
private fun Selectable(on: Boolean, content: @Composable () -> Unit) {
    if (on) SelectionContainer(Modifier.testTag("msg-selectable")) { content() } else content()
}

/**
 * What a long-press opens under a message: the reaction emoji when it can be reacted to ([react]), then Copy (the
 * whole message as written) and Select text; and the short "Copied" after a copy.
 */
@Composable
private fun MessageActionsPanel(actions: MessageActions, react: ((String) -> Unit)? = null, reaction: String? = null) {
    val c = Blueprint.colors
    val copy = actions.copy ?: return
    if (actions.copied) {
        Text("Copied", color = c.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp).testTag("msg-copied"))
    }
    if (!actions.open) return
    val clipboard = LocalClipboardManager.current
    Column(Modifier.padding(top = 6.dp).testTag("msg-actions")) {
        if (react != null) {
            Row(
                Modifier
                    .background(c.track, RoundedCornerShape(20.dp))
                    .padding(horizontal = 6.dp)
                    .testTag("msg-react-row"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Reactions.ALL.forEach { emoji ->
                    val chosen = emoji == reaction
                    Text(
                        emoji, fontSize = 22.sp,
                        modifier = Modifier
                            .then(if (chosen) Modifier.background(c.accent.copy(alpha = 0.3f), RoundedCornerShape(16.dp)) else Modifier)
                            .clickable(role = Role.Button, onClickLabel = if (chosen) "Remove $emoji" else "React $emoji") {
                                actions.open = false
                                react(emoji)
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .testTag(reactionTag(emoji)),
                    )
                }
            }
        }
        Row {
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(copy))
                actions.open = false
                actions.copied = true
            }, modifier = Modifier.testTag("msg-copy")) { Text("Copy") }
            TextButton(onClick = actions::select, modifier = Modifier.testTag("msg-select")) { Text("Select text") }
        }
    }
}

@Composable
private fun ToolsLine(t: ChatItem.Tools, onOpenHelper: (String) -> Unit) {
    val c = Blueprint.colors
    var open by rememberSaveable(t.key) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .border(1.dp, c.line, RoundedCornerShape(3.dp))
            .clickable { open = !open }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("msg-tools"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (t.running) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.accentText)
            Text((if (open) "▾ " else "▸ ") + t.summary, color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                modifier = Modifier.padding(start = if (t.running) 8.dp else 0.dp))
        }
        if (open) {
            t.tools.forEach { tool ->
                Text(
                    (if (tool.error) "✕ " else if (tool.done) "✓ " else "… ") + tool.summary,
                    color = if (tool.error) c.badText else c.text, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
                    maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp),
                )
                // An agent Claude started: its own log, the same one the helpers sheet opens.
                tool.helper?.let { id ->
                    Text("Open its log ›", color = c.accentText, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
                        modifier = Modifier.padding(start = 16.dp, top = 2.dp).clickable { onOpenHelper(id) }
                            .padding(vertical = 4.dp).testTag("tool-open-log"))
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
private fun PermissionCard(p: ChatItem.Permission, vm: ClaudeChatViewModel) {
    val c = Blueprint.colors
    Column(
        Modifier
            .fillMaxWidth()
            .border(1.dp, if (p.open) c.warn else c.line, RoundedCornerShape(4.dp))
            .background(if (p.open) c.warnBg else Color.Transparent, RoundedCornerShape(4.dp))
            .padding(12.dp)
            .testTag("permission-${p.id}"),
    ) {
        Text("PERMISSION NEEDED", color = c.warnText, fontFamily = BlueprintFonts.mono, fontSize = 11.sp)
        Text(permissionTitle(p.tool), color = c.text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
        Text(p.summary.substringAfter(": ", p.summary), color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp).fillMaxWidth().background(c.card, RoundedCornerShape(3.dp)).padding(8.dp))
        if (p.open) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = { vm.answer(p.id, true) }, modifier = Modifier.weight(1f).testTag("permission-allow")) { Text("Allow once") }
                OutlinedButton(onClick = { vm.answer(p.id, false) }, modifier = Modifier.weight(1f).testTag("permission-deny")) { Text("Deny") }
            }
        } else {
            Text(
                when {
                    p.answer == true -> "Allowed once"
                    p.auto -> "Denied (stopped)"
                    else -> "Denied"
                },
                color = if (p.answer == true) c.okText else c.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp).testTag("permission-answer"),
            )
        }
    }
}

@Composable
private fun FileCard(file: ChatFile, caption: String, downloaded: Long?, onOpen: () -> Unit) {
    val c = Blueprint.colors
    Row(
        Modifier
            .fillMaxWidth()
            .border(1.dp, c.line, RoundedCornerShape(4.dp))
            .background(c.card, RoundedCornerShape(4.dp))
            .padding(12.dp)
            .testTag("file-${file.name}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusBadge(file.name.substringAfterLast('.', "file").take(4).uppercase(), Tone.NEUTRAL)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(file.name, color = c.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOf(caption, size(file.size)).filter { it.isNotBlank() }.joinToString(" · "), color = c.muted, fontSize = 12.sp)
            if (downloaded != null && file.size > 0) {
                LinearProgressIndicator(progress = { downloaded.toFloat() / file.size }, Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
        OutlinedButton(onClick = onOpen, enabled = downloaded == null, modifier = Modifier.testTag("file-open-${file.name}")) { Text("Open") }
    }
}

@Composable
private fun Composer(state: ClaudeChatUiState, vm: ClaudeChatViewModel, busy: Boolean) {
    val c = Blueprint.colors
    var text by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris -> uris.forEach(vm::attach) }
    Column(Modifier.fillMaxWidth().background(c.background).padding(horizontal = 12.dp, vertical = 8.dp)) {
        state.attachments.forEach { a ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("attachment-${a.name}")) {
                Text("📎 ${a.name}", color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(
                    when {
                        a.error != null -> "failed"
                        a.done -> size(a.size)
                        a.size > 0 -> "${(100 * a.sent / a.size)}%"
                        else -> "…"
                    },
                    color = if (a.error != null) c.badText else c.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                )
                IconButton(onClick = { vm.removeAttachment(a.key) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Filled.Close, "Remove ${a.name}") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("chat-attach")) { Icon(Icons.Filled.AttachFile, "Attach") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    listOf("Photo or screenshot" to "image/*", "Audio file" to "audio/*", "Video" to "video/*", "File" to "*/*").forEach { (label, mime) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; pick.launch(mime) })
                    }
                }
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("Message") },
                maxLines = 5,
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.accentText, unfocusedBorderColor = c.line),
                modifier = Modifier.weight(1f).testTag("chat-input"),
            )
            if (busy && text.isBlank() && state.attachments.isEmpty()) {
                IconButton(onClick = vm::interrupt, modifier = Modifier.testTag("chat-stop")) { Icon(Icons.Filled.Stop, "Stop Claude") }
            } else {
                IconButton(
                    onClick = { vm.send(text); text = "" },
                    enabled = text.isNotBlank() || state.attachments.any { it.done },
                    modifier = Modifier.testTag("chat-send"),
                ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 8.dp, top = 2.dp)) {
            if (state.canPickMode) {
                ModePicker(state, vm, "chat-mode")
                Spacer(Modifier.size(10.dp))
            }
            Text("Files stay on the PC; they're downloaded only when you open them.", color = c.muted, fontSize = 10.sp,
                lineHeight = 13.sp, modifier = Modifier.weight(1f))
        }
    }
}

// ---------------------------------------------------------------------- permission mode

private val PermissionMode.icon: ImageVector
    get() = when (this) {
        PermissionMode.MANUAL -> Icons.Outlined.PanTool
        PermissionMode.ACCEPT_EDITS -> Icons.Outlined.EditNote
        PermissionMode.PLAN -> Icons.Outlined.Checklist
        PermissionMode.AUTO -> Icons.Outlined.AutoAwesome
    }

/** The chat's permission mode as a chip; tapping it opens "Select mode", like the Claude app's mode sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModePicker(state: ClaudeChatUiState, vm: ClaudeChatViewModel, tag: String) {
    val c = Blueprint.colors
    var open by remember { mutableStateOf(false) }
    val mode = state.mode
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .border(1.dp, c.line, RoundedCornerShape(3.dp))
            .clickable { open = true }
            .padding(horizontal = 8.dp, vertical = 5.dp)
            .semantics { contentDescription = "Permission mode: ${mode.label}" }
            .testTag(tag),
    ) {
        Icon(mode.icon, null, tint = c.accentText, modifier = Modifier.size(14.dp))
        Text(" ${mode.label}", color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 11.sp, maxLines = 1)
        if (state.pendingMode != null) {
            CircularProgressIndicator(Modifier.padding(start = 6.dp).size(10.dp), color = c.muted, strokeWidth = 1.5.dp)
        } else {
            Icon(Icons.Filled.ArrowDropDown, null, tint = c.muted, modifier = Modifier.size(16.dp))
        }
    }
    if (open) {
        ModalBottomSheet(onDismissRequest = { open = false }, containerColor = c.background,
            modifier = Modifier.testTag("mode-sheet")) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 28.dp)) {
                Text("Select mode", color = c.text, fontFamily = BlueprintFonts.sans, fontWeight = FontWeight.Bold,
                    fontSize = 20.sp, modifier = Modifier.padding(bottom = 4.dp))
                Text("How Claude asks before it acts in this chat. You can change it at any time, even mid-turn.",
                    color = c.muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 12.dp))
                PermissionMode.entries.forEach { m ->
                    val selected = m == mode
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .background(if (selected) c.card else Color.Transparent, RoundedCornerShape(3.dp))
                            .border(1.dp, if (selected) c.accentText else c.line, RoundedCornerShape(3.dp))
                            .clickable { open = false; vm.setPermissionMode(m) }
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                            .semantics { role = Role.RadioButton }
                            .testTag("mode-option-${m.wire}"),
                    ) {
                        Icon(m.icon, null, tint = if (selected) c.accentText else c.muted, modifier = Modifier.size(22.dp))
                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                            Text(m.label, color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                            Text(m.description, color = c.muted, fontSize = 13.sp)
                        }
                        if (selected) Icon(Icons.Filled.Check, "Selected", tint = c.accentText, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- speak mode

@Composable
private fun SpeakPanel(state: ClaudeChatUiState, folder: String, host: String, v: VoiceState, needsMic: Boolean,
                       vm: ClaudeChatViewModel) {
    val c = Blueprint.colors
    val scope = rememberCoroutineScope()
    val word = when (v.phase) {
        VoicePhase.IDLE -> "Ready"
        VoicePhase.LISTENING -> "Listening"
        VoicePhase.THINKING -> "Thinking"
        VoicePhase.SPEAKING -> "Speaking"
        VoicePhase.NEEDS_OK -> "Needs your OK"
    }
    val tone = when (v.phase) {
        VoicePhase.LISTENING -> c.okText
        VoicePhase.SPEAKING -> c.accentText
        VoicePhase.NEEDS_OK -> c.warnText
        else -> c.text
    }
    Column(
        Modifier
            .fillMaxSize()
            // Tap anywhere: cut Claude's voice short (the same as the wheel's play/pause button).
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                if (v.phase == VoicePhase.SPEAKING || v.phase == VoicePhase.NEEDS_OK) vm.voiceInput(VoiceInput.CutIn)
            }
            .padding(20.dp)
            .testTag("speak-panel"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$folder · $host", color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (state.canPickMode) ModePicker(state, vm, "speak-mode")
        }
        Spacer(Modifier.height(24.dp))
        Text(word, color = tone, fontFamily = BlueprintFonts.sans, fontWeight = FontWeight.Bold, fontSize = 44.sp,
            modifier = Modifier.testTag("speak-state"))
        Spacer(Modifier.height(16.dp))
        when (v.phase) {
            VoicePhase.LISTENING -> {
                Text(v.heard.ifBlank { "…" }, color = c.text, fontSize = 22.sp, modifier = Modifier.testTag("speak-heard"))
                Text(if (v.mic == MicMode.OPEN) "Hands-free · pause to send" else "Release to send", color = c.muted,
                    fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            }
            VoicePhase.THINKING -> {
                Text("“${v.heard}”", color = c.text, fontSize = 18.sp, modifier = Modifier.testTag("speak-heard"))
                if (v.activity.isNotBlank()) {
                    Text(v.activity, color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp).testTag("speak-activity"))
                }
                OutlinedButton(onClick = { vm.voiceInput(VoiceInput.StopWork) }, modifier = Modifier.padding(top = 16.dp).testTag("speak-stop-work")) {
                    Text("Stop Claude")
                }
            }
            VoicePhase.SPEAKING -> {
                Text(v.said, color = c.text, fontSize = 22.sp, modifier = Modifier.testTag("speak-said"))
                // Only a hand cuts in: the mic is off while Claude talks (it would hear the phone's own voice).
                Text("Tap anywhere, the mic or play/pause to cut in · full answer saved to chat", color = c.muted,
                    fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp).testTag("speak-hint"))
            }
            VoicePhase.NEEDS_OK -> {
                Text(v.said, color = c.text, fontSize = 20.sp, modifier = Modifier.testTag("speak-question"))
                v.question?.let { q ->
                    Text(q.summary.substringAfter(": ", q.summary), color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 10.dp).fillMaxWidth().background(c.card, RoundedCornerShape(3.dp)).padding(8.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 16.dp)) {
                    Button(onClick = { vm.voiceInput(VoiceInput.Yes) }, modifier = Modifier.weight(1f).heightIn(min = 64.dp).testTag("speak-yes")) {
                        Text("Yes, allow", fontSize = 18.sp)
                    }
                    OutlinedButton(onClick = { vm.voiceInput(VoiceInput.No) }, modifier = Modifier.weight(1f).heightIn(min = 64.dp).testTag("speak-no")) {
                        Text("No", fontSize = 18.sp)
                    }
                }
            }
            VoicePhase.IDLE -> {
                if (v.said.isNotBlank()) Text("“${v.said}”", color = c.muted, fontSize = 16.sp, modifier = Modifier.testTag("speak-said"))
                if (needsMic) {
                    Text("Allow the microphone to talk with Claude.", color = c.muted, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp).testTag("speak-needs-mic"))
                } else {
                    Text("Hold the mic to talk, or tap it to keep it open.", color = c.muted, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp))
                }
            }
        }
        v.error?.let { Text(it, color = c.badText, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp).testTag("speak-error")) }
        // Only while idle, so the keyboard never fights the live mic.
        if (v.phase == VoicePhase.IDLE) {
            OutlinedTextField(
                value = state.callName,
                onValueChange = vm::setCallName,
                label = { Text("What should Claude call you?") },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.accentText, unfocusedBorderColor = c.line),
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp).testTag("speak-name"),
            )
        }
        Spacer(Modifier.weight(1f))
        MicButton(v, onTap = { vm.voiceInput(VoiceInput.MicTapped) }, onPress = { vm.voiceInput(VoiceInput.MicPressed) },
            onRelease = { vm.voiceInput(VoiceInput.MicReleased) }, scope = scope)
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = vm::stopSpeaking, modifier = Modifier.testTag("speak-keyboard")) {
                Icon(Icons.Filled.Keyboard, null)
                Text("  Type instead")
            }
            if (v.phase == VoicePhase.SPEAKING) {
                TextButton(onClick = { vm.voiceInput(VoiceInput.CutIn) }, modifier = Modifier.testTag("speak-cut-in")) { Text("Cut in") }
            }
        }
    }
}

/** Tap: keep the mic open (hands-free). Hold: talk while held, send on release. */
@Composable
private fun MicButton(v: VoiceState, onTap: () -> Unit, onPress: () -> Unit, onRelease: () -> Unit, scope: kotlinx.coroutines.CoroutineScope) {
    val c = Blueprint.colors
    val live = v.phase == VoicePhase.LISTENING
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(112.dp)
                .background(if (live) c.ok else c.accent, CircleShape)
                // Its own node with a click action: TalkBack and switch access can open the mic without a gesture.
                .semantics(mergeDescendants = true) {
                    contentDescription = if (live) "Mic open" else "Mic"
                    role = Role.Button
                    onClick(label = if (live) "Close the mic" else "Open the mic") { onTap(); true }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        var held = false
                        val job: Job = scope.launch {
                            delay(HOLD_MS)
                            held = true
                            onPress()
                        }
                        tryAwaitRelease()
                        job.cancel()
                        if (held) onRelease() else onTap()
                    })
                }
                .testTag("speak-mic"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Mic, null, tint = if (live) c.card else c.onAccent, modifier = Modifier.size(48.dp))
            if (live && v.mic == MicMode.OPEN) {
                Icon(Icons.Filled.Lock, "Hands-free", tint = c.card, modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp).size(20.dp))
            }
        }
    }
    Text(
        when {
            live && v.mic == MicMode.OPEN -> "Mic open · tap to close"
            live -> "Listening while held"
            else -> "Hold to talk · tap for hands-free"
        },
        color = c.muted, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
}

private const val HOLD_MS = 350L

// ---------------------------------------------------------------------- helpers

private fun size(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

/** Opens a downloaded chat file in whatever app handles its type. */
private fun openFile(context: Context, file: File, mime: String) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(intent, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // nothing can open it; the chat still shows it
    }
}
