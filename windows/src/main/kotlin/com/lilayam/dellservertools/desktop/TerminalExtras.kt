package com.lilayam.dellservertools.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lilayam.dellservertools.core.ScriptUpload
import com.lilayam.dellservertools.core.SpecialKeys

/** Android's on-screen key row under the terminal; iDRAC profiles can switch it to the BIOS keys. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalKeyBar(isIdrac: Boolean, enabled: Boolean, onKey: (String) -> Unit) {
    var bios by remember { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.fillMaxWidth()) {
        if (isIdrac) {
            FilterChip(selected = bios, onClick = { bios = !bios }, label = { Text("BIOS keys") }, modifier = Modifier.testTag("bios-keys"))
        }
        (if (bios) SpecialKeys.bios else SpecialKeys.terminal).forEach { key ->
            OutlinedButton(onClick = { onKey(key.sequence) }, enabled = enabled, modifier = Modifier.testTag("key:${key.label}")) {
                Text(key.label)
            }
        }
    }
}

/** Android's "Paste script" dialog: the script is saved on the host and run there; it can also be loaded from a file. */
@Composable
fun PasteScriptDialog(onSave: (path: String, script: String, args: String, run: Boolean) -> Unit, onDismiss: () -> Unit) {
    var path by remember { mutableStateOf(ScriptUpload.DEFAULT_PATH) }
    var script by remember { mutableStateOf("") }
    var args by remember { mutableStateOf("") }
    var loadError by remember { mutableStateOf<String?>(null) }
    val pathValid = ScriptUpload.isValidPath(path)
    val canSave = pathValid && script.isNotBlank()
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)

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
                    modifier = Modifier.fillMaxWidth().testTag("script-path"),
                )
                OutlinedButton(
                    onClick = {
                        FilePicker.pick("Load a script")?.let { file ->
                            runCatching {
                                require(file.length() <= MAX_SCRIPT_BYTES) { "File is too large to be a script" }
                                file.readText(Charsets.UTF_8)
                            }.onSuccess {
                                script = it
                                loadError = null
                            }.onFailure { loadError = "Could not read that file: ${it.message}" }
                        }
                    },
                    modifier = Modifier.testTag("script-load"),
                ) { Text("Load from file...") }
                loadError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("script-load-error")) }
                OutlinedTextField(
                    value = script,
                    onValueChange = { script = it },
                    label = { Text("Script") },
                    placeholder = { Text("#!/bin/bash") },
                    minLines = 8,
                    maxLines = 14,
                    textStyle = mono,
                    modifier = Modifier.fillMaxWidth().testTag("script-body"),
                )
                OutlinedTextField(
                    value = args,
                    onValueChange = { args = it },
                    label = { Text("Arguments (optional)") },
                    singleLine = true,
                    textStyle = mono,
                    modifier = Modifier.fillMaxWidth().testTag("script-args"),
                )
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("script-cancel")) { Text("Cancel") }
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

private const val MAX_SCRIPT_BYTES = 1024 * 1024
