package com.lilayam.dellservertools.desktop.node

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
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.SpecialKeys
import com.lilayam.dellservertools.desktop.TerminalKeys
import com.lilayam.dellservertools.desktop.rememberControllerScope

/**
 * The node's shell or a container's console, as in the web UI but drawn by the app's own terminal, so it uses the
 * app's Proxmox login (no SSH password). Port of Android's ProxmoxShellScreen; the keyboard goes straight to the
 * terminal like the SSH terminal's, and the input line and key row stay for pasting and special keys.
 */
@Composable
fun ProxmoxShellScreen(wb: NodeWorkbench, tool: PveTool.Shell, nav: ToolNav) {
    val scope = rememberControllerScope()
    var attempt by remember { mutableIntStateOf(0) }
    val session = remember(attempt) {
        ProxmoxShellSession(scope, { wb.openTerminal(tool.node, tool.vmid) }, NodeWorkbench::describe).also { it.start() }
    }
    DisposableEffect(session) { onDispose { session.close() } }
    val state by session.state.collectAsState()
    val clipboard = LocalClipboardManager.current

    var input by remember { mutableStateOf("") }
    var fontSize by remember { mutableStateOf(13f) }
    val focus = remember { FocusRequester() }
    fun sendLine() {
        session.send(input + "\r")
        input = ""
    }

    // The command a launcher asked for (e.g. a container's login) goes out once per connection.
    var initialSent by remember(session) { mutableStateOf(false) }
    LaunchedEffect(state.connected) {
        if (state.connected) {
            if (!initialSent) tool.initialCommand?.let { session.send(it + "\r") }
            initialSent = true
            runCatching { focus.requestFocus() }
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ToolHeader(tool.title, onBack = nav.back) {
            TextButton(onClick = { fontSize = (fontSize - 1f).coerceAtLeast(7f) }, modifier = Modifier.testTag("shell-smaller")) { Text("A-") }
            TextButton(onClick = { fontSize = (fontSize + 1f).coerceAtMost(22f) }, modifier = Modifier.testTag("shell-larger")) { Text("A+") }
            TextButton(onClick = { clipboard.setText(AnnotatedString(session.copyableOutput())) }, modifier = Modifier.testTag("shell-copy")) {
                Text("Copy output")
            }
            TextButton(onClick = { attempt++ }, modifier = Modifier.testTag("shell-reconnect")) { Text("Reconnect") }
        }
        Text(
            state.status,
            style = MaterialTheme.typography.labelSmall,
            color = if (state.connected) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("shell-status"),
        )
        Box(
            Modifier.weight(1f).fillMaxWidth().background(Color.Black).focusRequester(focus).focusable()
                .onKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val typed = e.utf16CodePoint.takeIf { it > 0 }?.toChar()
                    val seq = TerminalKeys.sequence(e.key, e.isCtrlPressed, typed) ?: return@onKeyEvent false
                    session.send(seq)
                    true
                }
                .testTag("shell-terminal"),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState(), reverseScrolling = true).padding(4.dp)) {
                // One Text per screen so tests (and screen readers) can read the whole output.
                Text(
                    state.lines.joinToString("\n"),
                    color = Color(0xFFDDDDDD),
                    fontFamily = FontFamily.Monospace,
                    fontSize = fontSize.sp,
                    modifier = Modifier.testTag("shell-output"),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpecialKeys.terminal.forEach { key ->
                OutlinedButton(
                    onClick = { session.send(key.sequence) },
                    enabled = state.connected,
                    modifier = Modifier.testTag("shell-key-${key.label}"),
                ) { Text(key.label, fontSize = 13.sp) }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("e.g. pveversion") },
                singleLine = true,
                enabled = state.connected,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.weight(1f).testTag("shell-input"),
            )
            OutlinedButton(onClick = { sendLine() }, enabled = state.connected, modifier = Modifier.testTag("shell-send")) { Text("Send") }
        }
    }
}
