package com.lilayam.dellservertools.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.IdracCommands
import com.lilayam.dellservertools.core.QuickCommand
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType

@Composable
fun TerminalScreen(services: Services, profile: ServerProfile, initialCommand: String? = null, onBack: () -> Unit) {
    SecretGate(services, profile, onBack) { password ->
        val scope = rememberControllerScope()
        val controller = remember { TerminalController(scope, services.trust) }
        val state by controller.state.collectAsState()
        val focus = remember { FocusRequester() }
        var pending by remember { mutableStateOf<QuickCommand?>(null) }
        var pasteScript by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { controller.connect(profile, password) }
        LaunchedEffect(state.status) { if (state.status == ConnectionStatus.CONNECTED) focus.requestFocus() }
        // Once per connection of this screen, as Android: a reconnect does not re-run it.
        var initialSent by remember { mutableStateOf(initialCommand.isNullOrBlank()) }
        LaunchedEffect(state.status) {
            if (state.status == ConnectionStatus.CONNECTED && !initialSent && !initialCommand.isNullOrBlank()) {
                controller.sendLine(initialCommand)
                initialSent = true
            }
        }

        Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { controller.disconnect(); onBack() }, modifier = Modifier.testTag("back")) { Text("Back") }
                Text(state.status.name, modifier = Modifier.testTag("status").padding(top = 10.dp))
                if (state.status == ConnectionStatus.DISCONNECTED) {
                    Button(onClick = controller::reconnect, modifier = Modifier.testTag("reconnect")) { Text("Reconnect") }
                }
            }
            if (profile.type == ServerType.IDRAC6) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IdracCommands.quickCommands.forEach { q ->
                        FilterChip(
                            selected = false,
                            enabled = state.status == ConnectionStatus.CONNECTED,
                            onClick = { if (q.needsConfirmation) pending = q else controller.sendLine(q.command) },
                            label = { Text(q.label) },
                            modifier = Modifier.testTag("quick:${q.label}"),
                        )
                    }
                    FilterChip(
                        selected = false,
                        enabled = state.status == ConnectionStatus.CONNECTED,
                        onClick = { controller.sendRaw(IdracCommands.EXIT_SERIAL_CONSOLE) },
                        label = { Text("Exit console") },
                        modifier = Modifier.testTag("quick:Exit console"),
                    )
                }
            }
            if (profile.type != ServerType.IDRAC6) {
                OutlinedButton(
                    onClick = { pasteScript = true },
                    enabled = state.status == ConnectionStatus.CONNECTED,
                    modifier = Modifier.testTag("paste-script"),
                ) { Text("Paste script") }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("terminalError")) }
            state.message?.let { Text(it, modifier = Modifier.testTag("terminalMessage")) }
            TerminalKeyBar(profile.type == ServerType.IDRAC6, state.status == ConnectionStatus.CONNECTED, controller::sendRaw)
            Box(
                Modifier.fillMaxSize().background(Color.Black).focusRequester(focus).focusable()
                    .onKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                        val typed = e.utf16CodePoint.takeIf { it > 0 }?.toChar()
                        val seq = TerminalKeys.sequence(e.key, e.isCtrlPressed, typed) ?: return@onKeyEvent false
                        controller.sendRaw(seq)
                        true
                    }
                    .testTag("terminal"),
            ) {
                Column(Modifier.verticalScroll(rememberScrollState(), reverseScrolling = true).padding(4.dp)) {
                    // One Text per screen so tests (and screen readers) can read the whole output.
                    Text(
                        state.lines.joinToString("\n"),
                        color = Color(0xFFDDDDDD),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        modifier = Modifier.testTag("terminalText"),
                    )
                }
            }
        }
        if (pasteScript) PasteScriptDialog(controller::saveScript) { pasteScript = false }
        pending?.let { q ->
            AlertDialog(
                onDismissRequest = { pending = null },
                title = { Text(q.label) },
                text = { Text(q.description, modifier = Modifier.testTag("confirmText")) },
                confirmButton = {
                    TextButton(onClick = { controller.sendLine(q.command); pending = null }, modifier = Modifier.testTag("confirmYes")) {
                        Text("Send")
                    }
                },
                dismissButton = { TextButton(onClick = { pending = null }, modifier = Modifier.testTag("confirmNo")) { Text("Cancel") } },
            )
        }
        state.hostKeyPrompt?.let {
            FingerprintDialog("SSH host key", it, controller::acceptHostKey, controller::rejectHostKey)
        }
    }
}
