package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ClaudeSession
import com.lilayam.dellservertools.core.claude.SessionArchive
import com.lilayam.dellservertools.core.claude.SessionText
import java.text.DateFormat
import java.util.Date

/**
 * Every Claude conversation in a folder (what `claude --resume` lists on the PC, plus in-app chats): click one to
 * continue it here, archive to hide it (nothing is deleted), move it to Remote Control, rename it, or start a new one.
 */
@Composable
fun SessionsDialog(
    state: SessionListState,
    currentChat: String?,
    onOpen: (ClaudeSession) -> Unit,
    onNew: () -> Unit,
    onArchive: (ClaudeSession, Boolean) -> Unit,
    onShowArchived: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    canMove: Boolean = false,
    onMove: (ClaudeSession) -> Unit = {},
    canRename: Boolean = false,
    onRename: (ClaudeSession, String) -> Unit = { _, _ -> },
    /** The user agreed that archiving may stop Remote Control ([SessionListState.askStopRemoteControl]). */
    onArchiveStoppingRemoteControl: (ClaudeSession) -> Unit = {},
    onKeepRemoteControl: () -> Unit = {},
) {
    var askMove by remember { mutableStateOf<ClaudeSession?>(null) }
    var askRename by remember { mutableStateOf<ClaudeSession?>(null) }
    val now = System.currentTimeMillis() / 1000
    val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(min = 520.dp).testTag("sessions-sheet"),
        title = { Text(if (state.archived) "Archived sessions" else "Sessions") },
        text = {
            Column {
                Text(
                    if (state.archived) "Hidden from the list. Nothing was deleted; unarchive to bring one back."
                    else "Every Claude conversation in ${com.lilayam.dellservertools.core.claude.ClaudeAssistant.place(state.folder)}, newest first. Click one to continue it here.",
                    fontSize = 13.sp, modifier = Modifier.padding(bottom = 10.dp),
                )
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp).testTag("sessions-error")) }
                state.notice?.let { Text(it, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp).testTag("sessions-notice")) }
                when {
                    state.loading -> CircularProgressIndicator(Modifier.padding(16.dp).size(22.dp), strokeWidth = 2.dp)
                    state.sessions.isEmpty() -> Text(if (state.archived) "Nothing archived." else "No conversations here yet.",
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp).testTag("sessions-empty"))
                    else -> LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(state.sessions, key = { it.session }) { s ->
                            SessionRow(
                                s, current = s.chat != null && s.chat == currentChat,
                                ago = SessionText.ago(s.updated, now) { date.format(Date(it * 1000)) },
                                canMove = canMove && !s.archived && !s.remoteControl, moving = state.moving == s.session,
                                canRename = canRename && !s.archived,
                                onOpen = { onOpen(s) }, onArchive = { onArchive(s, !s.archived) }, onMove = { askMove = s },
                                onRename = { askRename = s },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { onShowArchived(!state.archived) }, modifier = Modifier.testTag("sessions-archived")) {
                    Text(if (state.archived) "Back to sessions" else "Show archived")
                }
                if (!state.archived) TextButton(onClick = onNew, modifier = Modifier.testTag("sessions-new")) { Text("New session") }
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("sessions-close")) { Text("Close") }
            }
        },
    )
    askMove?.let { s -> MoveToRemoteControlDialog(SessionText.title(s), onConfirm = { askMove = null; onMove(s) }, onDismiss = { askMove = null }) }
    askRename?.let { s -> RenameSessionDialog(s.title, onSave = { askRename = null; onRename(s, it) }, onDismiss = { askRename = null }) }
    state.askStopRemoteControl?.let { s ->
        AlertDialog(
            onDismissRequest = onKeepRemoteControl,
            modifier = Modifier.testTag("archive-rc-dialog"),
            title = { Text(SessionArchive.CONFIRM_TITLE) },
            text = { Text(SessionArchive.confirmText(SessionText.title(s))) },
            confirmButton = {
                TextButton(onClick = { onArchiveStoppingRemoteControl(s) }, modifier = Modifier.testTag("archive-rc-yes")) {
                    Text(SessionArchive.CONFIRM_BUTTON)
                }
            },
            dismissButton = { TextButton(onClick = onKeepRemoteControl, modifier = Modifier.testTag("archive-rc-no")) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SessionRow(
    s: ClaudeSession, current: Boolean, ago: String, canMove: Boolean, moving: Boolean, canRename: Boolean,
    onOpen: () -> Unit, onArchive: () -> Unit, onMove: () -> Unit, onRename: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .border(1.dp, if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(3.dp))
            .clickable(enabled = !s.archived, onClick = onOpen)
            .padding(start = 12.dp, top = 6.dp, bottom = 6.dp)
            .testTag("session-${s.session}"),
    ) {
        Column(Modifier.weight(1f)) {
            Text(SessionText.title(s), fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val tags = listOfNotNull(
                ago.takeIf { it.isNotBlank() },
                if (current) "open now" else null,
                if (s.busy) "working" else null,
                when {
                    moving -> "moving to Remote Control…"
                    s.remoteControl -> "in Remote Control"
                    s.chat != null -> "in app"
                    else -> "Remote Control or terminal"
                },
            )
            Text(tags.joinToString(" · "), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        }
        if (canRename) TextButton(onClick = onRename, modifier = Modifier.testTag("session-rename-${s.session}")) { Text("Rename") }
        if (canMove) {
            TextButton(onClick = onMove, enabled = !s.busy && !moving, modifier = Modifier.testTag("session-move-${s.session}")) { Text("To Remote Control") }
        }
        TextButton(onClick = onArchive, enabled = !s.busy, modifier = Modifier.testTag("session-archive-${s.session}")) {
            Text(if (s.archived) "Unarchive" else "Archive")
        }
    }
}

/** The longest name the agent takes (API.md, `sessions/rename`). */
const val MAX_SESSION_TITLE = 80

@Composable
fun RenameSessionDialog(current: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(TextFieldValue(current, TextRange(0, current.length))) }
    val name = text.text.trim().replace(Regex("\\s+"), " ")
    val ok = name.isNotEmpty() && name.length <= MAX_SESSION_TITLE
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("rename-dialog"),
        title = { Text("Rename session") },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it.copy(text = it.text.replace('\n', ' ')) }, singleLine = true,
                placeholder = { Text("Name") }, isError = name.length > MAX_SESSION_TITLE,
                supportingText = { Text("${name.length}/$MAX_SESSION_TITLE · shows in the Claude app and terminal too") },
                modifier = Modifier.fillMaxWidth().testTag("rename-field"),
            )
        },
        confirmButton = { TextButton(onClick = { onSave(name) }, enabled = ok, modifier = Modifier.testTag("rename-save")) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("rename-cancel")) { Text("Cancel") } },
    )
}

@Composable
fun MoveToRemoteControlDialog(title: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("move-rc-dialog"),
        title = { Text("Move to Remote Control?") },
        text = {
            Text("“$title” continues in Remote Control, so you can pick it up in the Claude app. It stops here in the " +
                "app (Remote Control already running in this folder restarts on it). Move it back any time from Sessions.")
        },
        confirmButton = { TextButton(onClick = onConfirm, modifier = Modifier.testTag("move-rc-yes")) { Text("Move") } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("move-rc-no")) { Text("Cancel") } },
    )
}

/**
 * What a Chat click opens when there is no in-app session to continue. While Remote Control runs in the folder: a new
 * session next to it, its conversation moved here, or the last in-app session. Without Remote Control (none yet, or all
 * archived): a new session, or the Sessions list.
 */
@Composable
fun StartChatDialog(folder: String, hasInApp: Boolean, rcRunning: Boolean = true, onSessions: () -> Unit = {},
                    onNew: () -> Unit, onTakeOver: () -> Unit, onLast: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("start-chat-dialog"),
        title = { Text(if (rcRunning) "Chat in the app" else "Start a session in $folder?") },
        text = {
            Text(if (rcRunning) {
                "Remote Control is running in $folder. An in-app session can run next to it as its own conversation, or take " +
                    "its conversation over."
            } else {
                "There is no open session here. Start a new one, or choose an earlier conversation from Sessions " +
                    "(archived ones too)."
            })
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onNew, modifier = Modifier.testTag("start-new")) {
                    Text(if (rcRunning) "New session alongside it" else "New session")
                }
                if (rcRunning) {
                    if (hasInApp) TextButton(onClick = onLast, modifier = Modifier.testTag("start-last")) { Text("Open the last in-app session") }
                    TextButton(onClick = onTakeOver, modifier = Modifier.testTag("start-take-over")) { Text("Move its conversation here (stops Remote Control)") }
                } else {
                    TextButton(onClick = onSessions, modifier = Modifier.testTag("start-sessions")) { Text("Choose from Sessions") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

/**
 * Claude's one-time folder trust question, asked here before the first session in a folder Claude hasn't been opened
 * in (before, only starting Remote Control or Claude in a terminal could answer it). Only a click on Trust answers it.
 */
@Composable
fun TrustFolderDialog(folder: String, path: String, onTrust: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("trust-folder-dialog"),
        title = { Text("Trust $folder?") },
        text = {
            Text("Claude hasn't worked in ${path.replace(Regex("^/home/[^/]+"), "~")} yet. Trusting it lets Claude read, " +
                "change and run files there, including the folder's own hooks, settings and MCP servers. " +
                "Only trust folders whose files you know. This is the same question Claude asks on the PC, asked once.")
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onTrust, modifier = Modifier.testTag("trust-folder-yes")) { Text("Trust and start") }
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("trust-folder-no")) { Text("Cancel") }
            }
        },
    )
}
