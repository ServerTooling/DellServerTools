package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ClaudeMemory
import com.lilayam.dellservertools.core.claude.ClaudeUsage
import com.lilayam.dellservertools.core.claude.ClaudeUsageFormat
import com.lilayam.dellservertools.core.claude.MemoryDraft
import com.lilayam.dellservertools.core.claude.MemoryFilter
import com.lilayam.dellservertools.core.claude.MemoryRules
import com.lilayam.dellservertools.core.claude.MemoryType
import com.lilayam.dellservertools.core.claude.UsageGauge
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun updatedText(epoch: Long): String =
    DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault()).format(Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()))

/** The assistant's memory on a Linux PC: search, view, edit, add and delete (the Android MemoryScreen). */
@Composable
fun MemoryScreen(services: Services, profile: ServerProfile, onBack: () -> Unit, openNote: String? = null) {
    val scope = rememberControllerScope()
    val controller = remember(profile.id) { MemoryController(scope) }
    val client = remember(profile) { ClaudeAccess.client(services, profile) }
    DisposableEffect(controller, client) {
        client?.let(controller::open)
        // Coming from a search hit: show that note first (back leads to the list).
        if (client != null && openNote != null) controller.show(openNote)
        onDispose { }
    }
    if (client == null) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${profile.displayName} isn't paired with this computer yet.", modifier = Modifier.testTag("memory-unpaired"))
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
        }
        return
    }
    MemoryContent(profile, controller, onBack)
}

@Composable
internal fun MemoryContent(profile: ServerProfile, controller: MemoryController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { if (!controller.back()) onBack() }, modifier = Modifier.testTag("back")) { Text("Back") }
            Column(Modifier.weight(1f)) {
                Text("Memory", style = MaterialTheme.typography.headlineSmall)
                Text(profile.displayName, style = MaterialTheme.typography.labelMedium)
            }
            if (state.pane == MemoryPane.Browse) {
                OutlinedButton(onClick = controller::reload, modifier = Modifier.testTag("memory-refresh")) { Text("Refresh") }
                Button(onClick = { controller.edit(null) }, modifier = Modifier.testTag("memory-add")) { Text("Add") }
            }
        }
        if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        when (val pane = state.pane) {
            MemoryPane.Browse -> MemoryList(state, controller)
            is MemoryPane.Detail -> MemoryDetail(pane.name, state, controller) { confirmDelete = pane.name }
            is MemoryPane.Form -> MemoryForm(pane.name, state, controller)
        }
    }
    confirmDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this memory?") },
            text = { Text("$name will be removed from the PC. Claude sessions there stop seeing it.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = null; controller.delete(name) }, modifier = Modifier.testTag("memory-delete-confirm")) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }, modifier = Modifier.testTag("memory-delete-cancel")) { Text("Cancel") } },
        )
    }
}

@Composable
private fun MemoryList(state: MemoryUiState, controller: MemoryController) {
    val shown = MemoryFilter.apply(state.memories, state.query)
    LazyColumn(
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize().testTag("memory-list"),
    ) {
        item {
            OutlinedTextField(
                value = state.query, onValueChange = controller::setQuery, singleLine = true, label = { Text("Search memories") },
                modifier = Modifier.fillMaxWidth().testTag("memory-search"),
            )
        }
        state.error?.let { item { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("memory-error")) } }
        if (state.error == null && !state.loading && state.memories.isEmpty()) {
            item { Text("No memories yet. Add one, or use Remember this.", modifier = Modifier.testTag("memory-empty")) }
        } else if (state.query.isNotBlank() && shown.isEmpty()) {
            item { Text("Nothing matches \"${state.query.trim()}\".", modifier = Modifier.testTag("memory-no-match")) }
        }
        if (shown.isNotEmpty()) item { Text("MEMORIES [${shown.size}]", style = MaterialTheme.typography.labelLarge) }
        items(shown, key = { it.name }) { m ->
            Card(onClick = { controller.show(m.name) }, modifier = Modifier.fillMaxWidth().testTag("memory-row-${m.name}")) {
                Column(Modifier.padding(14.dp)) {
                    Text(m.name, style = MaterialTheme.typography.titleMedium)
                    Text(m.description, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 2.dp))
                    Text("${m.type.label} · ${updatedText(m.updated)}", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun MemoryDetail(name: String, state: MemoryUiState, controller: MemoryController, onDelete: () -> Unit) {
    val m = state.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("memory-detail-name"))
        state.actionError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("memory-error")) }
        if (m == null) {
            if (state.actionError == null) CircularProgressIndicator()
            return@Column
        }
        Text("${m.type.label} · updated ${updatedText(m.updated)}", style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("memory-detail-meta"))
        Text(m.description, modifier = Modifier.testTag("memory-detail-description"))
        Card(Modifier.fillMaxWidth()) {
            Text(m.body.orEmpty().ifEmpty { "(no text)" }, fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                modifier = Modifier.padding(14.dp).testTag("memory-detail-body"))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { controller.edit(name) }, enabled = !state.busy, modifier = Modifier.testTag("memory-edit")) { Text("Edit") }
            OutlinedButton(onClick = onDelete, enabled = !state.busy, modifier = Modifier.testTag("memory-delete")) { Text("Delete") }
        }
    }
}

@Composable
private fun MemoryForm(name: String?, state: MemoryUiState, controller: MemoryController) {
    val isNew = name == null
    val original: ClaudeMemory? = state.current?.takeIf { it.name == name }
    var n by remember(name) { mutableStateOf(name ?: "") }
    var description by remember(name, original?.name) { mutableStateOf(original?.description ?: "") }
    var type by remember(name, original?.name) { mutableStateOf((original?.type ?: MemoryType.USER).wire) }
    var body by remember(name, original?.name) { mutableStateOf(original?.body ?: "") }
    val nameProblem = if (isNew && n.isNotEmpty()) MemoryRules.nameError(n) else null
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = n, onValueChange = { n = it.trim() }, enabled = isNew, singleLine = true, label = { Text("Name") },
            placeholder = { Text("tea-preference") }, isError = nameProblem != null,
            supportingText = { Text(nameProblem ?: if (isNew) "Lowercase words joined by dashes; it is the file name." else "A name can't change.") },
            modifier = Modifier.fillMaxWidth().testTag("memory-field-name"),
        )
        OutlinedTextField(
            value = description, onValueChange = { description = it }, singleLine = true, label = { Text("Description (one line)") },
            supportingText = { Text("${MemoryRules.collapse(description).length}/${MemoryRules.DESCRIPTION_MAX}") },
            modifier = Modifier.fillMaxWidth().testTag("memory-field-description"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MemoryType.entries.forEach { t ->
                FilterChip(selected = type == t.wire, onClick = { type = t.wire }, label = { Text(t.label) }, modifier = Modifier.testTag("memory-type-${t.wire}"))
            }
        }
        OutlinedTextField(
            value = body, onValueChange = { body = it }, minLines = 5, label = { Text("Text (Markdown)") },
            modifier = Modifier.fillMaxWidth().testTag("memory-field-body"),
        )
        state.actionError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("memory-error")) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { controller.save(MemoryDraft(n, description, MemoryType.of(type), body), isNew) },
                enabled = !state.busy && (!isNew || n.isNotEmpty()), modifier = Modifier.testTag("memory-save"),
            ) { Text("Save") }
            OutlinedButton(onClick = { controller.back() }, modifier = Modifier.testTag("memory-cancel")) { Text("Cancel") }
        }
    }
}

/** The "Remember this" dialog: a text box and Save. */
@Composable
internal fun RememberDialog(status: CaptureStatus, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remember this") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, minLines = 3, label = { Text("What should Claude remember?") },
                    modifier = Modifier.fillMaxWidth().testTag("memory-capture-text"),
                )
                (status as? CaptureStatus.Failed)?.let {
                    Text(it.message, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("memory-capture-status"))
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(text) }, enabled = text.isNotBlank() && status != CaptureStatus.Saving, modifier = Modifier.testTag("memory-capture-save")) {
                Text(if (status == CaptureStatus.Saving) "Saving…" else "Save")
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss, modifier = Modifier.testTag("memory-capture-cancel")) { Text("Cancel") } },
    )
}

/** The Control Deck's memory shortcuts: open the Memory screen, or save a thought right away. */
@Composable
internal fun MemoryCard(note: String?, onOpen: () -> Unit, onRemember: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("memory-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("MEMORY", style = MaterialTheme.typography.labelLarge)
            Text("Long-term notes Claude sessions on this PC can read.", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            note?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.testTag("memory-saved-note")) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRemember, modifier = Modifier.testTag("remember-this")) { Text("Remember this") }
                OutlinedButton(onClick = onOpen, modifier = Modifier.testTag("open-memory")) { Text("Memory") }
            }
        }
    }
}

/**
 * Claude use in the 5-hour and 7-day windows, with who spent it. Always marked an estimate: it is counted from the PC's
 * transcripts, and the bars show how far through each window we are (the plan's limits aren't published).
 */
@Composable
internal fun UsageCard(usage: ClaudeUsage) {
    // Saveable: a lazy list drops an item's plain remember state when it scrolls out of view.
    var bySession by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().testTag("usage-card")) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("CLAUDE USE", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                Text("ESTIMATE", fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.testTag("usage-estimate"))
            }
            ClaudeUsageFormat.gauges(usage).forEach { Gauge(it) }
            Text(ClaudeUsageFormat.caveat(usage), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                modifier = Modifier.padding(top = 10.dp).testTag("usage-caveat"))
            if (usage.folders.isNotEmpty() || usage.sessions.isNotEmpty()) {
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Who spent it", fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    FilterChip(!bySession, { bySession = false }, label = { Text("Folders") }, modifier = Modifier.testTag("usage-by-folder"))
                    FilterChip(bySession, { bySession = true }, label = { Text("Sessions") }, modifier = Modifier.testTag("usage-by-session"))
                }
                ClaudeUsageFormat.who(usage, bySession).forEachIndexed { i, r ->
                    Column(Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {}.testTag("usage-who-$i")) {
                        Text(r.label, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        LinearProgressIndicator(progress = { r.share }, modifier = Modifier.fillMaxWidth().padding(top = 3.dp))
                        Text(r.text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun Gauge(g: UsageGauge) {
    val tag = g.title.lowercase()
    Column(Modifier.padding(top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(g.title.uppercase(), fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(64.dp))
            LinearProgressIndicator(progress = { g.elapsed }, modifier = Modifier.weight(1f).testTag("usage-$tag-bar"))
        }
        Text(g.headline, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.padding(start = 64.dp, top = 3.dp).testTag("usage-$tag-total"))
        g.parts?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.padding(start = 64.dp).testTag("usage-$tag-parts")) }
        Text(g.reset, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.padding(start = 64.dp).testTag("usage-$tag-reset"))
    }
}
