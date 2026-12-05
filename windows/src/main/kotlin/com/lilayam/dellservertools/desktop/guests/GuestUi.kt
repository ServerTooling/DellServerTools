package com.lilayam.dellservertools.desktop.guests

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.proxmox.GuestType

/** Where inside the guest screens the user is; the desktop counterpart of the Android `Screen.*` guest entries. */
sealed interface GuestRoute {
    data class CreateCt(val node: String) : GuestRoute
    data class CreateVm(val node: String) : GuestRoute
    data class EditGuest(val node: String, val type: GuestType, val vmid: Int, val name: String) : GuestRoute
    data class CloneGuest(val node: String, val type: GuestType, val vmid: Int, val name: String) : GuestRoute
    /** Restore a backup; [vmid] lists only that guest's backups, [volid] preselects one. */
    data class Restore(val node: String, val vmid: Int? = null, val volid: String? = null) : GuestRoute
    data class Guest(val node: String, val type: GuestType, val vmid: Int, val name: String) : GuestRoute
}

/** A back stack; [back] past the first route calls [onExit]. */
class GuestNav(first: GuestRoute, private val onExit: () -> Unit) {
    private val stack = mutableStateListOf(first)
    val current: GuestRoute? get() = stack.lastOrNull()
    fun navigate(route: GuestRoute) { stack.add(route) }
    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else onExit()
    }
}

/** What the ported screens need from their surroundings; stands in for Android's AppViewModels. */
class GuestEnv(val proxmox: GuestsController, val servers: GuestNav) {
    var message by mutableStateOf<String?>(null)
    /** Opens the profile's SSH shell with a command run once connected (Android's openShell); null if the host has none. */
    var openShell: ((String) -> Unit)? = null
    /** Opens a node tool (termproxy console, VNC, firewall, graphs) over the guest screens; null if the host has none. */
    var openTool: ((com.lilayam.dellservertools.desktop.node.PveTool) -> Unit)? = null
}

/** Android shows controller messages as snackbars; here the host draws the latest one in a line. */
@Composable
internal fun ForwardMessages(message: String?, vms: GuestEnv, clear: () -> Unit) {
    LaunchedEffect(message) {
        message?.let {
            vms.message = it
            clear()
        }
    }
}

@Composable
internal fun BusyBar(busy: String?, onStop: (() -> Unit)? = null) {
    if (busy == null) return
    var confirmStop by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("busyBar")) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 16.dp)) {
            Text("$busy…", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f).padding(vertical = 4.dp))
            if (onStop != null) {
                TextButton(onClick = { confirmStop = true }, modifier = Modifier.testTag("busy-stop")) {
                    Text("Stop", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (confirmStop && onStop != null) {
        ConfirmDialog(
            title = "Stop \"$busy\"?",
            text = "The server aborts the task. What it already did (e.g. part of a copied disk) may stay behind.",
            confirmLabel = "Stop task",
            onConfirm = onStop,
            onDismiss = { confirmStop = false },
        )
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, confirmLabel: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm()
                    onDismiss()
                },
                modifier = Modifier.testTag("confirm-go"),
            ) { Text(confirmLabel, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("confirm-cancel")) { Text("Cancel") } },
    )
}

/** A destructive action confirmed by typing a name or ID. */
@Composable
internal fun TypedConfirmDialog(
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

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = modifier)
}

@Composable
internal fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(10.dp).background(color, RoundedCornerShape(2.dp)))
}
