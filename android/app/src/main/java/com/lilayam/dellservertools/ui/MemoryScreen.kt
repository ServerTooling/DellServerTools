package com.lilayam.dellservertools.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.ServerType
import com.lilayam.dellservertools.core.claude.ClaudeMemory
import com.lilayam.dellservertools.core.claude.MemoryDraft
import com.lilayam.dellservertools.core.claude.MemoryFilter
import com.lilayam.dellservertools.core.claude.MemoryRules
import com.lilayam.dellservertools.core.claude.MemoryType
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.SectionLabel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun updatedText(epoch: Long): String =
    DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault()).format(Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()))

/** The assistant's memory on a Linux PC: search, view, edit, add and delete (agent feature `memory`). */
@Composable
fun MemoryScreen(profile: ServerProfile, vms: AppViewModels, openNote: String? = null) {
    val vm: MemoryViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    var confirmDelete by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(profile.id, profile.host, profile.port) {
        val client = vms.servers.claudeClient(profile)
        if (client == null) vms.servers.edit(profile) else {
            vm.open(client)
            // Coming from a search hit: show that note first (back leads to the list).
            if (openNote != null) vm.show(openNote)
        }
    }
    BackHandler(enabled = state.pane != MemoryPane.Browse) { vm.back() }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "Memory", eyebrow = profile.displayName,
            onBack = { if (!vm.back()) vms.servers.back() },
        ) {
            if (state.pane == MemoryPane.Browse) {
                IconButton(onClick = { vm.reload() }, modifier = Modifier.testTag("memory-refresh")) { Icon(Icons.Filled.Refresh, "Refresh") }
                IconButton(onClick = { vm.edit(null) }, modifier = Modifier.testTag("memory-add")) { Icon(Icons.Filled.Add, "Add a memory") }
            }
        }
        if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Blueprint.colors.accent)
        when (val pane = state.pane) {
            MemoryPane.Browse -> MemoryList(state, vm)
            is MemoryPane.Detail -> MemoryDetail(pane.name, state, vm) { confirmDelete = pane.name }
            is MemoryPane.Form -> MemoryForm(pane.name, state, vm)
        }
    }
    confirmDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this memory?") },
            text = { Text("$name will be removed from the PC. Claude sessions there stop seeing it.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = null; vm.delete(name) }, modifier = Modifier.testTag("memory-delete-confirm")) {
                    Text("Delete", color = Blueprint.colors.badText)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }, modifier = Modifier.testTag("memory-delete-cancel")) { Text("Cancel") } },
        )
    }
}

@Composable
private fun MemoryList(state: MemoryUiState, vm: MemoryViewModel) {
    val shown = MemoryFilter.apply(state.memories, state.query)
    LazyColumn(
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize().testTag("memory-list"),
    ) {
        item {
            OutlinedTextField(
                value = state.query, onValueChange = vm::setQuery, singleLine = true, label = { Text("Search memories") },
                modifier = Modifier.fillMaxWidth().testTag("memory-search"),
            )
        }
        state.error?.let { item { Text(it, color = Blueprint.colors.badText, modifier = Modifier.testTag("memory-error")) } }
        if (state.error == null && !state.loading && state.memories.isEmpty()) {
            item { Text("No memories yet. Add one, or use Remember this.", style = BlueprintText.meta, modifier = Modifier.testTag("memory-empty")) }
        } else if (state.query.isNotBlank() && shown.isEmpty()) {
            item { Text("Nothing matches \"${state.query.trim()}\".", style = BlueprintText.meta, modifier = Modifier.testTag("memory-no-match")) }
        }
        if (shown.isNotEmpty()) item { SectionLabel("Memories [${shown.size}]") }
        items(shown, key = { it.name }) { m ->
            Card(onClick = { vm.show(m.name) }, modifier = Modifier.fillMaxWidth().testTag("memory-row-${m.name}")) {
                Column(Modifier.padding(14.dp)) {
                    Text(m.name, style = BlueprintText.name)
                    Text(m.description, style = BlueprintText.meta, modifier = Modifier.padding(top = 2.dp))
                    Text("${m.type.label} · ${updatedText(m.updated)}", style = BlueprintText.meta, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun MemoryDetail(name: String, state: MemoryUiState, vm: MemoryViewModel, onDelete: () -> Unit) {
    val m = state.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(name, style = BlueprintText.name, modifier = Modifier.testTag("memory-detail-name"))
        state.actionError?.let { Text(it, color = Blueprint.colors.badText, modifier = Modifier.testTag("memory-error")) }
        if (m == null) {
            if (state.actionError == null) CircularProgressIndicator()
            return@Column
        }
        Text("${m.type.label} · updated ${updatedText(m.updated)}", style = BlueprintText.meta, modifier = Modifier.testTag("memory-detail-meta"))
        Text(m.description, modifier = Modifier.testTag("memory-detail-description"), color = Blueprint.colors.text)
        Card(Modifier.fillMaxWidth()) {
            Text(
                m.body.orEmpty().ifEmpty { "(no text)" }, fontFamily = BlueprintFonts.mono, fontSize = 13.sp, color = Blueprint.colors.text,
                modifier = Modifier.padding(14.dp).testTag("memory-detail-body"),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.edit(name) }, enabled = !state.busy, modifier = Modifier.testTag("memory-edit")) { Text("Edit") }
            OutlinedButton(onClick = onDelete, enabled = !state.busy, modifier = Modifier.testTag("memory-delete")) { Text("Delete") }
        }
    }
}

@Composable
private fun MemoryForm(name: String?, state: MemoryUiState, vm: MemoryViewModel) {
    val isNew = name == null
    val original: ClaudeMemory? = state.current?.takeIf { it.name == name }
    var n by rememberSaveable(name) { mutableStateOf(name ?: "") }
    var description by rememberSaveable(name, original?.name) { mutableStateOf(original?.description ?: "") }
    var type by rememberSaveable(name, original?.name) { mutableStateOf((original?.type ?: MemoryType.USER).wire) }
    var body by rememberSaveable(name, original?.name) { mutableStateOf(original?.body ?: "") }
    val nameProblem = if (isNew && n.isNotEmpty()) MemoryRules.nameError(n) else null
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = n, onValueChange = { n = it.trim() }, enabled = isNew, singleLine = true, label = { Text("Name") },
            placeholder = { Text("tea-preference") }, isError = nameProblem != null,
            supportingText = { Text(nameProblem ?: if (isNew) "Lowercase words joined by dashes; it is the file name." else "A name can't change.") },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().testTag("memory-field-name"),
        )
        OutlinedTextField(
            value = description, onValueChange = { description = it }, singleLine = true, label = { Text("Description (one line)") },
            supportingText = { Text("${MemoryRules.collapse(description).length}/${MemoryRules.DESCRIPTION_MAX}") },
            modifier = Modifier.fillMaxWidth().testTag("memory-field-description"),
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MemoryType.entries.forEach { t ->
                FilterChip(selected = type == t.wire, onClick = { type = t.wire }, label = { Text(t.label) },
                    modifier = Modifier.testTag("memory-type-${t.wire}"))
            }
        }
        OutlinedTextField(
            value = body, onValueChange = { body = it }, minLines = 5, label = { Text("Text (Markdown)") },
            modifier = Modifier.fillMaxWidth().testTag("memory-field-body"),
        )
        state.actionError?.let { Text(it, color = Blueprint.colors.badText, modifier = Modifier.testTag("memory-error")) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.save(MemoryDraft(n, description, MemoryType.of(type), body), isNew) },
                enabled = !state.busy && (!isNew || n.isNotEmpty()), modifier = Modifier.testTag("memory-save"),
            ) { Text("Save") }
            OutlinedButton(onClick = { vm.back() }, modifier = Modifier.testTag("memory-cancel")) { Text("Cancel") }
        }
    }
}

/** The quick-capture text box with its Save button, for the "Remember this" dialog and the share screen. */
@Composable
fun CaptureForm(initial: String, status: CaptureStatus, onSave: (String) -> Unit, onCancel: (() -> Unit)? = null) {
    var text by rememberSaveable { mutableStateOf(initial) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text, onValueChange = { text = it }, minLines = 3, label = { Text("What should Claude remember?") },
            modifier = Modifier.fillMaxWidth().testTag("memory-capture-text"),
        )
        when (status) {
            is CaptureStatus.Failed -> Text(status.message, color = Blueprint.colors.badText, modifier = Modifier.testTag("memory-capture-status"))
            is CaptureStatus.Saved -> Text("Saved as ${status.name}.", color = Blueprint.colors.okText, modifier = Modifier.testTag("memory-capture-status"))
            else -> {}
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onSave(text) }, enabled = text.isNotBlank() && status != CaptureStatus.Saving,
                modifier = Modifier.testTag("memory-capture-save"),
            ) { Text(if (status == CaptureStatus.Saving) "Saving…" else "Save") }
            onCancel?.let { OutlinedButton(onClick = it, modifier = Modifier.testTag("memory-capture-cancel")) { Text("Cancel") } }
        }
    }
}

/** Opened by sharing text to the app: saves it as a memory on a paired Linux PC (the only one, or the one picked). */
@Composable
fun MemoryShareScreen(screen: Screen.MemoryShare, vms: AppViewModels) {
    val vm: MemoryViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val servers by vms.servers.state.collectAsStateWithLifecycle()
    val pcs = servers.profiles.filter { it.type == ServerType.LINUX_CLAUDE && vms.servers.claudeClient(it) != null }
    var picked by remember { mutableStateOf<String?>(null) }
    val pc = pcs.firstOrNull { it.id == picked } ?: pcs.singleOrNull()

    LaunchedEffect(state.capture) {
        (state.capture as? CaptureStatus.Saved)?.let {
            vms.servers.showMessage("Saved to memory as ${it.name}.")
            vm.clearCapture()
            vms.servers.home()
        }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(title = "Remember this", eyebrow = "Shared text", onBack = { vm.clearCapture(); vms.servers.back() })
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                pcs.isEmpty() -> Text("Pair a Linux PC first (Add a Linux PC on the home screen); memory lives on it.",
                    modifier = Modifier.testTag("memory-share-nopc"), color = Blueprint.colors.text)
                pc == null -> {
                    Text("Which PC should remember it?", color = Blueprint.colors.text)
                    pcs.forEach { p ->
                        OutlinedButton(onClick = { picked = p.id }, modifier = Modifier.fillMaxWidth().testTag("memory-share-pc-${p.id}")) {
                            Text(p.displayName)
                        }
                    }
                }
                else -> {
                    Text("Saved on ${pc.displayName}", style = BlueprintText.meta)
                    CaptureForm(
                        initial = screen.text, status = state.capture,
                        onSave = { t -> vms.servers.claudeClient(pc)?.let { c -> vm.capture(c, t, screen.subject) } },
                        onCancel = { vm.clearCapture(); vms.servers.back() },
                    )
                }
            }
        }
    }
}
