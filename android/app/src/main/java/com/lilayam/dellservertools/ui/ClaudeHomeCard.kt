package com.lilayam.dellservertools.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.ConnectionState
import com.lilayam.dellservertools.core.claude.ConnectionsState
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import com.lilayam.dellservertools.ui.theme.OutlinedButton

/** The Control Deck's Home entry: the assistant chat (typed or spoken), a quick question, and its connections. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeCard(hasQuick: Boolean, onChat: (folder: String, speak: Boolean, target: ChatTarget) -> Unit, onConnections: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("home-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Home", style = BlueprintText.name)
            Text("Your assistant on this PC, not tied to a project.", color = Blueprint.colors.muted,
                fontFamily = BlueprintFonts.mono, fontSize = 12.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onChat(ClaudeAssistant.HOME_FOLDER, false, ChatTarget.Last) }, modifier = Modifier.testTag("home-open")) {
                    Text("Open Home")
                }
                OutlinedButton(onClick = { onChat(ClaudeAssistant.HOME_FOLDER, true, ChatTarget.Last) }, modifier = Modifier.testTag("home-speak")) {
                    Text("Speak")
                }
                if (hasQuick) {
                    OutlinedButton(onClick = { onChat(ClaudeAssistant.QUICK_FOLDER, false, ChatTarget.New) }, modifier = Modifier.testTag("home-quick")) {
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
fun ConnectionsDialog(state: ConnectionsState, onDismiss: () -> Unit) {
    val c = Blueprint.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("connections"),
        title = { Text("Connections") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent)
                listOfNotNull(state.error, state.status?.error, state.status?.connectionsError).forEach {
                    Text(it, color = c.badText, fontSize = 13.sp, modifier = Modifier.testTag("connections-error"))
                }
                if (state.empty) Text("No connections yet.", modifier = Modifier.testTag("connections-empty"))
                state.status?.connections.orEmpty().forEach { x ->
                    Column(Modifier.testTag("connection-${x.name}")) {
                        Text(x.name, style = BlueprintText.name)
                        Text(
                            x.state.label, fontSize = 12.sp, fontFamily = BlueprintFonts.mono,
                            color = when (x.state) {
                                ConnectionState.STARTED -> c.okText
                                ConnectionState.FAILED -> c.badText
                                else -> c.muted
                            },
                            modifier = Modifier.testTag("connection-state-${x.name}"),
                        )
                        x.error?.let { Text(it, fontSize = 13.sp, modifier = Modifier.testTag("connection-error-${x.name}")) }
                    }
                }
                Text("As of the last time Home ran. Edit connections.json in the assistant folder on the PC to change them.",
                    color = c.muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("connections-close")) { Text("Close") } },
    )
}
