package com.lilayam.dellservertools.desktop.node

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.proxmox.ProxmoxClient
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay

/** Android's TopAppBar with a back arrow: a title row with Back and optional [actions]. */
@Composable
fun ToolHeader(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onBack, modifier = Modifier.testTag("tool-back")) { Text("Back") }
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).testTag("tool-title"))
        actions()
    }
}

@Composable
fun BusyBar(busy: String?, onStop: (() -> Unit)? = null) {
    if (busy == null) return
    var confirmStop by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("busy-bar")) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$busy...", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f).padding(vertical = 4.dp))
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
            TextButton(onClick = {
                onConfirm()
                onDismiss()
            }, modifier = Modifier.testTag("confirm-ok")) { Text(confirmLabel, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("confirm-cancel")) { Text("Cancel") } },
    )
}

/** The last action's outcome ("... : done"), which Android shows as a snackbar. */
@Composable
fun MessageLine(message: String?, onClear: () -> Unit) {
    if (message == null) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(message, modifier = Modifier.weight(1f).testTag("tool-message"), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onClear, modifier = Modifier.testTag("tool-message-dismiss")) { Text("Dismiss") }
    }
}

@Composable
fun AutoRefresh(enabled: Boolean, intervalMs: Long, refresh: () -> Unit) {
    // On Dispatchers.Default: a delay loop on the UI clock keeps Compose UI tests from ever going idle.
    LaunchedEffect(enabled) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            while (enabled) {
                delay(intervalMs)
                refresh()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChipRow(items: List<Pair<String, String>>, selected: String, tag: String, onSelect: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { (value, label) ->
            FilterChip(
                selected = selected == value,
                onClick = { onSelect(value) },
                label = { Text(label) },
                modifier = Modifier.testTag("$tag-${value.ifEmpty { "any" }}"),
            )
        }
    }
}

@Composable
fun Dropdown(label: String, items: List<Pair<String, String>>, selected: String, tag: String? = null, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val shown = items.firstOrNull { it.first == selected }?.second ?: ""
    Column(Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { expanded = !expanded },
            enabled = items.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().then(if (tag != null) Modifier.testTag(tag) else Modifier),
        ) { Text("$label: $shown") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            items.forEach { (value, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        onSelect(value)
                        expanded = false
                    },
                    modifier = Modifier.then(if (tag != null) Modifier.testTag("$tag-${value.ifEmpty { "any" }}") else Modifier),
                )
            }
        }
    }
}

@Composable
fun NumField(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true, modifier = modifier)
}

@Composable
fun CheckRow(label: String, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, modifier = modifier)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun RuleField(label: String, value: String, tag: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.trim()) },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

/** Loads [block] whenever [version] changes; null while loading, with the error text on failure. */
@Composable
fun <T> rememberLoaded(wb: NodeWorkbench, version: Int, block: (ProxmoxClient) -> T): Pair<T?, String?> {
    var value by remember { mutableStateOf<T?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(version) {
        wb.fetch(block).onSuccess { value = it; error = null }.onFailure { error = it.message }
    }
    return value to error
}

fun LazyListScope.loading(value: Any?, error: String?) {
    if (value == null) item { Text(error ?: "Loading...") }
}

fun formatStorageTime(epochSeconds: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochSeconds * 1000))
