package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.ConnectionState
import com.lilayam.dellservertools.core.claude.ConnectionsState

/** The Control Deck's Home entry (as on Android, without Speak: voice is phone-only). */
@Composable
internal fun HomeCard(hasQuick: Boolean, onChat: (folder: String, target: ChatTarget) -> Unit, onConnections: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("home-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("HOME", style = MaterialTheme.typography.labelLarge)
            Text("Your assistant on this PC, not tied to a project.", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last) }, modifier = Modifier.testTag("home-open")) { Text("Open Home") }
                if (hasQuick) {
                    OutlinedButton(onClick = { onChat(ClaudeAssistant.QUICK_FOLDER, ChatTarget.New) }, modifier = Modifier.testTag("home-quick")) {
                        Text("Quick question")
                    }
                }
                OutlinedButton(onClick = onConnections, modifier = Modifier.testTag("home-connections")) { Text("Connections") }
            }
        }
    }
}

/** Home's MCP servers, read-only: they are edited in connections.json on the PC. */
@Composable
internal fun ConnectionsDialog(state: ConnectionsState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("connections"),
        title = { Text("Connections") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Plain text, not a progress bar: an endless animation keeps Compose UI tests from going idle.
                if (state.loading) Text("Asking the PC…")
                listOfNotNull(state.error, state.status?.error, state.status?.connectionsError).forEach {
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.testTag("connections-error"))
                }
                if (state.empty) Text("No connections yet.", modifier = Modifier.testTag("connections-empty"))
                state.status?.connections.orEmpty().forEach { x ->
                    Column(Modifier.testTag("connection-${x.name}")) {
                        Text(x.name, fontWeight = FontWeight.SemiBold)
                        Text(
                            x.state.label, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                            color = when (x.state) {
                                ConnectionState.STARTED -> DeckColors.ok
                                ConnectionState.FAILED -> DeckColors.bad
                                else -> DeckColors.off
                            },
                            modifier = Modifier.testTag("connection-state-${x.name}"),
                        )
                        x.error?.let { Text(it, fontSize = 13.sp, modifier = Modifier.testTag("connection-error-${x.name}")) }
                    }
                }
                Text("As of the last time Home ran. Edit connections.json in the assistant folder on the PC to change them.", fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("connections-close")) { Text("Close") } },
    )
}
