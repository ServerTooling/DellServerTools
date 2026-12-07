package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.desktop.Services
import com.lilayam.dellservertools.desktop.rememberControllerScope

/** Search over a Linux PC's conversations and memory notes: a chat hit opens that conversation, a note opens in Memory. */
@Composable
fun SearchScreen(
    services: Services,
    profile: ServerProfile,
    onBack: () -> Unit,
    onOpenChat: (folder: String, session: String) -> Unit,
    onOpenNote: (name: String) -> Unit,
) {
    val scope = rememberControllerScope()
    val controller = remember(profile.id) { SearchController(scope) }
    val client = remember(profile) { ClaudeAccess.client(services, profile) }
    DisposableEffect(controller, client) {
        client?.let(controller::open)
        onDispose { }
    }
    if (client == null) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${profile.displayName} isn't paired with this computer yet.", modifier = Modifier.testTag("search-unpaired"))
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
        }
        return
    }
    SearchContent(profile, controller, onBack, onOpenChat, onOpenNote)
}

@Composable
internal fun SearchContent(
    profile: ServerProfile,
    controller: SearchController,
    onBack: () -> Unit,
    onOpenChat: (folder: String, session: String) -> Unit,
    onOpenNote: (name: String) -> Unit,
) {
    val state by controller.state.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack, modifier = Modifier.testTag("back")) { Text("Back") }
            Column(Modifier.weight(1f)) {
                Text("Search", style = MaterialTheme.typography.headlineSmall)
                Text(profile.displayName, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (state.searching) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("search-progress"))
        LazyColumn(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize().testTag("search-list"),
        ) {
            item(key = "search/input") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = state.query, onValueChange = controller::setQuery, singleLine = true,
                        label = { Text("Search conversations and notes") },
                        modifier = Modifier.weight(1f).testTag("search-input").onKeyEvent {
                            if (it.key == Key.Enter && it.type == KeyEventType.KeyUp) { controller.search(); true } else false
                        },
                    )
                    Button(onClick = controller::search, enabled = !state.searching, modifier = Modifier.testTag("search-go")) { Text("Search") }
                }
            }
            state.error?.let { err -> item(key = "search/error") { Text(err, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("search-error")) } }
            val r = state.results
            if (r != null) {
                r.partialNotice()?.let { n -> item(key = "search/partial") { Text(n, modifier = Modifier.testTag("search-partial")) } }
                if (r.isEmpty) item(key = "search/none") { Text("Nothing matches \"${state.searchedFor}\".", modifier = Modifier.testTag("search-none")) }
                if (r.chats.isNotEmpty()) item(key = "search/chats-label") { Text("CONVERSATIONS [${r.chats.size}]", style = MaterialTheme.typography.labelLarge) }
                items(r.chats, key = { "search/chat/${it.folder}/${it.session}" }) { h ->
                    Card(onClick = { onOpenChat(h.folder, h.session) }, modifier = Modifier.fillMaxWidth().testTag("search-chat-${h.session}")) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(h.title.ifBlank { h.session.take(8) }, style = MaterialTheme.typography.titleMedium)
                            Text(h.folder, style = MaterialTheme.typography.labelMedium)
                            h.snippets.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                        }
                    }
                }
                if (r.notes.isNotEmpty()) item(key = "search/notes-label") { Text("MEMORY NOTES [${r.notes.size}]", style = MaterialTheme.typography.labelLarge) }
                items(r.notes, key = { "search/note/${it.name}" }) { n ->
                    Card(onClick = { onOpenNote(n.name) }, modifier = Modifier.fillMaxWidth().testTag("search-note-${n.name}")) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(n.name, style = MaterialTheme.typography.titleMedium)
                            Text(n.description, style = MaterialTheme.typography.labelMedium)
                            Text(n.snippet, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

/** The deck's shortcut to Search (shown only when the agent has the `search` feature). */
@Composable
internal fun SearchCard(onOpen: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("search-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("SEARCH", style = MaterialTheme.typography.labelLarge)
            Text("Find text in this PC's Claude conversations and memory notes.", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            OutlinedButton(onClick = onOpen, modifier = Modifier.testTag("open-search")) { Text("Search") }
        }
    }
}
