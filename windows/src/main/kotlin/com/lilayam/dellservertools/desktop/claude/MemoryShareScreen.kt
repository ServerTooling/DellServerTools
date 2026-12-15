package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope
import com.lilayam.dellservertools.desktop.share.SharedText

/**
 * Android's share target on Windows: text from Send to, the tray's clipboard item or the command line, saved as a
 * memory on a paired Linux PC (the only one, or the one picked). [onDone] gets the confirmation to show.
 */
@Composable
fun MemoryShareScreen(services: Services, shared: SharedText, onDone: (String?) -> Unit) {
    val scope = rememberControllerScope()
    val controller = remember { MemoryController(scope) }
    val state by controller.state.collectAsState()
    val profiles by services.profiles.collectAsState()
    val pcs = profiles.filter { it.type == ServerType.LINUX_CLAUDE && ClaudeAccess.client(services, it) != null }
    var picked by remember { mutableStateOf<String?>(null) }
    val pc = pcs.firstOrNull { it.id == picked } ?: pcs.singleOrNull()
    var text by remember(shared) { mutableStateOf(shared.text) }

    LaunchedEffect(state.capture) {
        (state.capture as? CaptureStatus.Saved)?.let { onDone("Saved to memory as ${it.name}.") }
    }
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()).widthIn(max = 900.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { controller.clearCapture(); onDone(null) }, modifier = Modifier.testTag("back")) { Text("Back") }
            Column {
                Text("Remember this", style = MaterialTheme.typography.headlineSmall)
                Text(shared.subject ?: "Shared text", style = MaterialTheme.typography.labelMedium)
            }
        }
        when {
            pcs.isEmpty() -> Text("Pair a Linux PC first (Add Linux PC on the Servers screen); memory lives on it.",
                modifier = Modifier.testTag("memory-share-nopc"))
            pc == null -> {
                Text("Which PC should remember it?")
                pcs.forEach { p ->
                    OutlinedButton(onClick = { picked = p.id }, modifier = Modifier.fillMaxWidth().testTag("memory-share-pc-${p.id}")) {
                        Text(p.displayName)
                    }
                }
            }
            else -> {
                Text("Saved on ${pc.displayName}", style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("memory-share-target"))
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, minLines = 4, label = { Text("What should Claude remember?") },
                    modifier = Modifier.fillMaxWidth().testTag("memory-capture-text"),
                )
                (state.capture as? CaptureStatus.Failed)?.let {
                    Text(it.message, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("memory-capture-status"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { ClaudeAccess.client(services, pc)?.let { c -> controller.capture(c, text, shared.subject) } },
                        enabled = text.isNotBlank() && state.capture != CaptureStatus.Saving,
                        modifier = Modifier.testTag("memory-capture-save"),
                    ) { Text(if (state.capture == CaptureStatus.Saving) "Saving..." else "Save") }
                    OutlinedButton(onClick = { controller.clearCapture(); onDone(null) }, modifier = Modifier.testTag("memory-capture-cancel")) {
                        Text("Cancel")
                    }
                }
            }
        }
    }
}
