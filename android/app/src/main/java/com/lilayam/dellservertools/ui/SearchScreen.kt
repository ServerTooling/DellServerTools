package com.lilayam.dellservertools.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.BlueprintText
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.ScreenHeader
import com.lilayam.dellservertools.ui.theme.SectionLabel

/** Search over a Linux PC's conversations and memory notes; a chat hit opens that conversation, a note opens in Memory. */
@Composable
fun SearchScreen(profile: ServerProfile, vms: AppViewModels) {
    val vm: SearchViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()

    LaunchedEffect(profile.id, profile.host, profile.port) {
        val client = vms.servers.claudeClient(profile)
        if (client == null) vms.servers.edit(profile) else vm.open(client)
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(title = "Search", eyebrow = profile.displayName, onBack = { vms.servers.back() })
        if (state.searching) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("search-progress"), color = Blueprint.colors.accent)
        LazyColumn(
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize().testTag("search-list"),
        ) {
            item(key = "search/input") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.query, onValueChange = vm::setQuery, singleLine = true,
                        label = { Text("Search conversations and notes") },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { vm.search() }),
                        modifier = Modifier.weight(1f).testTag("search-input"),
                    )
                    Button(onClick = { vm.search() }, enabled = !state.searching, modifier = Modifier.testTag("search-go")) { Text("Search") }
                }
            }
            state.error?.let { err -> item(key = "search/error") { Text(err, color = Blueprint.colors.badText, modifier = Modifier.testTag("search-error")) } }
            val r = state.results
            if (r != null) {
                r.partialNotice()?.let { n -> item(key = "search/partial") { Text(n, style = BlueprintText.meta, modifier = Modifier.testTag("search-partial")) } }
                if (r.isEmpty) {
                    item(key = "search/none") { Text("Nothing matches \"${state.searchedFor}\".", style = BlueprintText.meta, modifier = Modifier.testTag("search-none")) }
                }
                if (r.chats.isNotEmpty()) item(key = "search/chats-label") { SectionLabel("Conversations [${r.chats.size}]") }
                items(r.chats, key = { "search/chat/${it.folder}/${it.session}" }) { h ->
                    Card(
                        onClick = { vms.servers.navigate(Screen.ClaudeChat(profile.id, h.folder, target = ChatTarget.Session(h.session))) },
                        modifier = Modifier.fillMaxWidth().testTag("search-chat-${h.session}"),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(h.title.ifBlank { h.session.take(8) }, style = BlueprintText.name)
                            Text(h.folder, style = BlueprintText.meta)
                            h.snippets.forEach { Text(it, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, color = Blueprint.colors.muted) }
                        }
                    }
                }
                if (r.notes.isNotEmpty()) item(key = "search/notes-label") { SectionLabel("Memory notes [${r.notes.size}]") }
                items(r.notes, key = { "search/note/${it.name}" }) { n ->
                    Card(
                        onClick = { vms.servers.navigate(Screen.Memory(profile.id, open = n.name)) },
                        modifier = Modifier.fillMaxWidth().testTag("search-note-${n.name}"),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(n.name, style = BlueprintText.name)
                            Text(n.description, style = BlueprintText.meta)
                            Text(n.snippet, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, color = Blueprint.colors.muted)
                        }
                    }
                }
            }
        }
    }
}

/** The deck's shortcut to Search (shown only when the agent has the `search` feature). */
@Composable
fun SearchCard(onOpen: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("search-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Find text in this PC's Claude conversations and memory notes.",
                color = Blueprint.colors.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
            )
            OutlinedButton(onClick = onOpen, modifier = Modifier.testTag("open-search")) { Text("Search") }
        }
    }
}
