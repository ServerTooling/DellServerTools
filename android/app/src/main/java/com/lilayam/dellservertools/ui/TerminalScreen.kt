package com.lilayam.dellservertools.ui

import com.lilayam.dellservertools.ui.theme.Blueprint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TextDecrease
import androidx.compose.material.icons.filled.TextIncrease
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.lilayam.dellservertools.ui.theme.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilayam.dellservertools.core.IdracCommands
import com.lilayam.dellservertools.core.ProxmoxShellCommands
import com.lilayam.dellservertools.core.QuickCommand
import com.lilayam.dellservertools.core.ScriptUpload
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.SpecialKey
import com.lilayam.dellservertools.core.SpecialKeys

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(profile: ServerProfile, vms: AppViewModels, initialCommand: String? = null) {
    val vm = vms.terminal
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val isIdrac = profile.type == ServerType.IDRAC6

    LaunchedEffect(profile.id) {
        val password = vms.servers.password(profile)
        if (password.isNullOrEmpty()) {
            vms.servers.back()
            vms.servers.openShell(profile)
        } else {
            vm.ensureConnected(profile, password)
        }
    }
    LaunchedEffect(state.authFailed) {
        if (state.authFailed) vms.servers.forgetSessionPassword(profile.id)
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            vms.servers.showMessage(it)
            vm.clearMessage()
        }
    }

    var input by rememberSaveable { mutableStateOf("") }
    var fontSize by rememberSaveable { mutableFloatStateOf(12f) }
    var showBiosKeys by rememberSaveable { mutableStateOf(false) }
    var pendingCommand by remember { mutableStateOf<QuickCommand?>(null) }
    var showHelp by remember { mutableStateOf(false) }
    var showPasteScript by remember { mutableStateOf(false) }
    var showSelectText by remember { mutableStateOf(false) }
    val connected = state.status == ConnectionStatus.CONNECTED && state.profileId == profile.id
    val lines = if (state.profileId == profile.id) state.lines else emptyList()

    // Drop straight into a guest (e.g. `pct enter 103`) once the host shell is up, exactly once.
    var initialSent by rememberSaveable(profile.id, initialCommand) { mutableStateOf(initialCommand.isNullOrBlank()) }
    LaunchedEffect(connected, initialCommand) {
        if (connected && !initialSent && !initialCommand.isNullOrBlank()) {
            vm.sendLine(initialCommand)
            initialSent = true
        }
    }
    // A new connection is a new host shell, so a guest shell enters the guest again.
    ReconnectWhenBack(state.dropped && state.profileId == profile.id) {
        initialSent = initialCommand.isNullOrBlank()
        vm.reconnect()
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        TopAppBar(
            title = {
                Column {
                    Text(
                        if (isIdrac) profile.displayName else "${profile.displayName} shell",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(
                            when (state.status) {
                                ConnectionStatus.CONNECTED -> Blueprint.colors.ok
                                ConnectionStatus.CONNECTING -> Blueprint.colors.warn
                                ConnectionStatus.DISCONNECTED -> Blueprint.colors.bad
                            },
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            when (state.status) {
                                ConnectionStatus.CONNECTED -> "Connected"
                                ConnectionStatus.CONNECTING -> "Connecting…"
                                ConnectionStatus.DISCONNECTED -> "Disconnected"
                            },
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            },
            navigationIcon = {
                IconButton(onClick = { vms.servers.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            },
            actions = {
                IconButton(onClick = { fontSize = (fontSize - 1f).coerceAtLeast(7f) }) {
                    Icon(Icons.Filled.TextDecrease, "Smaller text")
                }
                IconButton(onClick = { fontSize = (fontSize + 1f).coerceAtMost(22f) }) {
                    Icon(Icons.Filled.TextIncrease, "Larger text")
                }
                IconButton(onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Terminal output", vm.copyableOutput()))
                }) { Icon(Icons.Filled.ContentCopy, "Copy output") }
                IconButton(onClick = vm::clear) { Icon(Icons.Filled.DeleteSweep, "Clear") }
                if (isIdrac) {
                    IconButton(onClick = { vms.servers.openScreen(profile) }) {
                        Icon(Icons.Filled.DesktopWindows, "Server screen")
                    }
                }
                if (isIdrac) {
                    IconButton(onClick = { showHelp = true }) { Icon(Icons.AutoMirrored.Filled.HelpOutline, "Help") }
                }
                if (connected) {
                    IconButton(onClick = vm::disconnect) { Icon(Icons.Filled.LinkOff, "Disconnect") }
                } else {
                    IconButton(
                        onClick = {
                            if (state.authFailed) {
                                vms.servers.back()
                                vms.servers.openShell(profile)
                            } else {
                                vm.reconnect()
                            }
                        },
                        enabled = state.status == ConnectionStatus.DISCONNECTED,
                    ) { Icon(Icons.Filled.Refresh, "Reconnect") }
                }
            },
        )

        state.error?.takeIf { state.profileId == profile.id }?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isIdrac) {
                item {
                    AssistChip(
                        onClick = { vm.sendRaw(IdracCommands.EXIT_SERIAL_CONSOLE) },
                        label = { Text("Exit console (Ctrl+\\)") },
                        enabled = connected,
                    )
                }
            }
            if (!isIdrac) {
                item {
                    AssistChip(
                        onClick = { showPasteScript = true },
                        label = { Text("Paste script") },
                        leadingIcon = {
                            Icon(Icons.Filled.ContentPaste, null, Modifier.size(AssistChipDefaults.IconSize))
                        },
                        enabled = connected,
                        modifier = Modifier.testTag("paste-script"),
                    )
                }
            }
            items(if (isIdrac) IdracCommands.quickCommands else ProxmoxShellCommands.quickCommands) { command ->
                AssistChip(
                    onClick = {
                        when {
                            command.needsConfirmation -> pendingCommand = command
                            command == IdracCommands.serialConsole -> {
                                vm.sendLine(command.command)
                                vm.sendRaw("\r", delayMs = IdracCommands.SERIAL_CONSOLE_WAKE_DELAY_MS)
                            }
                            else -> vm.sendLine(command.command)
                        }
                    },
                    label = { Text(command.label) },
                    enabled = connected,
                    colors = if (command.needsConfirmation) {
                        AssistChipDefaults.assistChipColors(labelColor = MaterialTheme.colorScheme.error)
                    } else {
                        AssistChipDefaults.assistChipColors()
                    },
                )
            }
        }

        TerminalOutput(
            lines = lines,
            fontSize = fontSize,
            onLongPress = { showSelectText = true },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )

        KeyRow(
            keys = if (showBiosKeys) SpecialKeys.bios else SpecialKeys.terminal,
            enabled = connected,
            leading = {
                if (isIdrac) {
                    FilterChip(
                        selected = showBiosKeys,
                        onClick = { showBiosKeys = !showBiosKeys },
                        label = { Text("BIOS keys") },
                    )
                }
            },
            onKey = vm::sendRaw,
        )

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text(if (isIdrac) "e.g. racadm getsysinfo" else "e.g. qm list") },
                singleLine = true,
                enabled = connected,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Send,
                ),
                keyboardActions = KeyboardActions(onSend = {
                    vm.sendLine(input)
                    input = ""
                }),
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    vm.sendLine(input)
                    input = ""
                },
                enabled = connected,
            ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
        }
    }

    pendingCommand?.let { command ->
        ConfirmDialog(
            title = "${command.label}?",
            text = "${command.description}\n\nCommand: ${command.command}",
            confirmLabel = command.label,
            onConfirm = { vm.sendLine(command.command) },
            onDismiss = { pendingCommand = null },
        )
    }
    state.hostKeyPrompt?.takeIf { state.profileId == profile.id }?.let { prompt ->
        TrustDialog("SSH host key", prompt, onAccept = vm::acceptHostKey, onReject = vm::rejectHostKey)
    }
    if (showHelp) IdracHelpDialog(onDismiss = { showHelp = false })
    if (showPasteScript) {
        PasteScriptDialog(
            onSave = { path, script, args, run -> vm.saveScript(path, script, args, run) },
            onDismiss = { showPasteScript = false },
        )
    }
    if (showSelectText) {
        SelectTextDialog(
            text = vm.copyableOutput(),
            fontSize = fontSize,
            onCopyAll = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Terminal output", vm.copyableOutput()))
            },
            onDismiss = { showSelectText = false },
        )
    }
}

/** Multi-line paste box: the shell's own input is one line, and Android drops the line breaks of a paste there. */
@Composable
private fun PasteScriptDialog(
    onSave: (path: String, script: String, args: String, run: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var path by rememberSaveable { mutableStateOf(ScriptUpload.DEFAULT_PATH) }
    var script by rememberSaveable { mutableStateOf("") }
    var args by rememberSaveable { mutableStateOf("") }
    val pathValid = ScriptUpload.isValidPath(path)
    val canSave = pathValid && script.isNotBlank()
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    val plain = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paste script") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text("Save as") },
                    singleLine = true,
                    isError = !pathValid,
                    supportingText = { if (!pathValid) Text("An absolute file path, e.g. /root/setup.sh") },
                    textStyle = mono,
                    keyboardOptions = plain.copy(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth().testTag("script-path"),
                )
                OutlinedTextField(
                    value = script,
                    onValueChange = { script = it },
                    label = { Text("Script") },
                    placeholder = { Text("#!/bin/bash") },
                    minLines = 8,
                    maxLines = 14,
                    textStyle = mono,
                    keyboardOptions = plain,
                    modifier = Modifier.fillMaxWidth().testTag("script-body"),
                )
                OutlinedTextField(
                    value = args,
                    onValueChange = { args = it },
                    label = { Text("Arguments (optional)") },
                    singleLine = true,
                    textStyle = mono,
                    keyboardOptions = plain,
                    modifier = Modifier.fillMaxWidth().testTag("script-args"),
                )
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(
                    onClick = {
                        onSave(path, script, args, false)
                        onDismiss()
                    },
                    enabled = canSave,
                    modifier = Modifier.testTag("script-save"),
                ) { Text("Save only") }
                TextButton(
                    onClick = {
                        onSave(path, script, args, true)
                        onDismiss()
                    },
                    enabled = canSave,
                    modifier = Modifier.testTag("script-run"),
                ) { Text("Save & run", fontWeight = FontWeight.Bold) }
            }
        },
    )
}

/**
 * The terminal output as one selectable text, so Android's long-press handles can pick any lines. One text
 * (not the live per-line list) keeps the line breaks when several lines are copied.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelectTextDialog(text: String, fontSize: Float, onCopyAll: () -> Unit, onDismiss: () -> Unit) {
    val vScroll = rememberScrollState()
    // Open at the end, where the latest output is.
    LaunchedEffect(vScroll.maxValue) { vScroll.scrollTo(vScroll.maxValue) }
    // The dialog window draws behind the system bars (like the edge-to-edge activity), so the app bar takes the
    // status bar inset and the text keeps clear of the navigation bar; otherwise the last lines can't be selected.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF101010)) {
            Column {
                TopAppBar(
                    title = {
                        Column {
                            Text("Select text", style = MaterialTheme.typography.titleMedium)
                            Text("Long-press and drag, then Copy", style = MaterialTheme.typography.labelSmall)
                        }
                    },
                    navigationIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "Close") } },
                    actions = {
                        TextButton(
                            onClick = {
                                onCopyAll()
                                onDismiss()
                            },
                            modifier = Modifier.testTag("select-copy-all"),
                        ) { Text("Copy all") }
                    },
                )
                SelectionContainer(
                    Modifier.weight(1f).fillMaxWidth().navigationBarsPadding()
                        .verticalScroll(vScroll).horizontalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = text,
                        color = Color(0xFFE0E0E0),
                        fontFamily = FontFamily.Monospace,
                        fontSize = fontSize.sp,
                        lineHeight = (fontSize * 1.2f).sp,
                        softWrap = false,
                        modifier = Modifier.padding(8.dp).testTag("select-text"),
                    )
                }
            }
        }
    }
}

@Composable
internal fun TerminalOutput(lines: List<String>, fontSize: Float, onLongPress: () -> Unit, modifier: Modifier) {
    val listState = rememberLazyListState()
    val hScroll = rememberScrollState()
    var followOutput by remember { mutableStateOf(true) }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            followOutput = lastVisible >= info.totalItemsCount - 2
        }
    }
    LaunchedEffect(lines.size, lines.lastOrNull()) {
        if (followOutput && lines.isNotEmpty()) listState.scrollToItem(lines.size - 1)
    }

    Surface(
        modifier = modifier
            .testTag("terminal-output")
            .pointerInput(Unit) { detectTapGestures(onLongPress = { onLongPress() }) },
        color = Color(0xFF101010),
    ) {
        Box(Modifier.horizontalScroll(hScroll)) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(8.dp),
                // Wide enough for 80 monospace columns.
                modifier = Modifier.width((fontSize * 0.62f * (TerminalViewModel.COLUMNS + 2)).dp),
            ) {
                itemsIndexed(lines) { _, line ->
                    Text(
                        text = line.ifEmpty { " " },
                        color = Color(0xFFE0E0E0),
                        fontFamily = FontFamily.Monospace,
                        fontSize = fontSize.sp,
                        lineHeight = (fontSize * 1.2f).sp,
                        softWrap = false,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun KeyRow(
    keys: List<SpecialKey>,
    enabled: Boolean,
    leading: @Composable () -> Unit,
    onKey: (String) -> Unit,
) {
    HorizontalDivider()
    LazyRow(
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item { leading() }
        items(keys) { key ->
            OutlinedButton(
                onClick = { onKey(key.sequence) },
                enabled = enabled,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(36.dp),
            ) { Text(key.label, fontSize = 13.sp) }
        }
    }
}

@Composable
private fun IdracHelpDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("iDRAC6 console") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "You are at the iDRAC's own prompt (/admin1->). It understands racadm commands, not Linux " +
                        "commands. Use the chips at the top for power, logs and system info.",
                )
                Text("Server console is blank?", fontWeight = FontWeight.SemiBold)
                Text(
                    "\"Server console\" (console com2) connects you to the server's serial port COM2. You only " +
                        "see something if the server is using that port; your keystrokes are sent to it but " +
                        "nothing echoes until a program on the server answers.",
                )
                Text(
                    "1. Login prompt (no reboot needed): open your Proxmox server's SSH shell in this app and " +
                        "tap \"Enable iDRAC console login\" (runs serial-getty on ttyS1). Then come back, tap " +
                        "\"Server console\" and press Enter: you get \"login:\".\n\n" +
                        "2. Linux boot messages: add console=tty0 console=ttyS1,115200n8 to the kernel command " +
                        "line (GRUB_CMDLINE_LINUX_DEFAULT in /etc/default/grub, then update-grub; or " +
                        "/etc/kernel/cmdline + proxmox-boot-tool refresh) and reboot.\n\n" +
                        "3. BIOS / POST screens: in BIOS (F2) > Serial Communication choose \"On with Console " +
                        "Redirection via COM2\", Failsafe Baud Rate 115200, Redirection After Boot Enabled. " +
                        "This needs a monitor or the graphical console once.",
                    fontSize = 13.sp,
                )
                Text("Graphical console (the real screen)", fontWeight = FontWeight.SemiBold)
                Text(
                    "The iDRAC6 graphical console only exists as an old Java program. Run it in Docker on an " +
                        "always-on x86 computer other than this server (it can't show its own reboot), e.g. " +
                        "the domistyle/idrac6 image, and put its address (http://that-computer:5800) in " +
                        "\"Graphical console URL\" when editing this iDRAC. A screen button then appears here.",
                )
                Text("\"BIOS keys\" sends F2 / F10 / F11 / F12 while the server boots over the serial console.")
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}
