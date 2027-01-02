package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.AssistantStatus
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeAssistant
import com.lilayam.dellservertools.core.claude.ClaudeChatInfo
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.ClaudeKey
import com.lilayam.dellservertools.core.claude.ClaudeMode
import com.lilayam.dellservertools.core.claude.ClaudeStats
import com.lilayam.dellservertools.core.claude.ClaudeStatsFormat
import com.lilayam.dellservertools.core.claude.ConnectionState
import com.lilayam.dellservertools.core.claude.DeckFolders
import com.lilayam.dellservertools.core.claude.DeckNavState
import com.lilayam.dellservertools.core.claude.DeckNavigator
import com.lilayam.dellservertools.core.claude.FolderRow
import com.lilayam.dellservertools.core.claude.FolderSplit
import com.lilayam.dellservertools.core.claude.FolderState
import com.lilayam.dellservertools.core.claude.FoldersTab
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.LiveSessionsState
import com.lilayam.dellservertools.core.claude.NeedsYouItem
import com.lilayam.dellservertools.core.claude.NowModel
import com.lilayam.dellservertools.core.claude.NowStatus
import com.lilayam.dellservertools.core.claude.Pressure
import com.lilayam.dellservertools.core.claude.RunningItem
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.desktop.ExternalLinks
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val Body = 14.sp
private val prettyModels = mapOf(
    "claude-opus-5-5" to "Opus 5.5", "claude-sonnet-5-5" to "Sonnet 5.5",
    "claude-haiku-5-5" to "Haiku 5.5", "claude-fable-5-2" to "Fable 5.2",
)

internal class NowActions(
    val openFolder: (String) -> Unit,
    val openRun: (String) -> Unit,
    val openChat: (folder: String, target: ChatTarget) -> Unit,
    val openSessions: (String) -> Unit,
    val retry: () -> Unit,
    val dismissFinished: () -> Unit,
    val unpin: (String) -> Unit,
    /** Answers Claude's trust question for a folder, then runs the callback; null when the agent can't (no `trust`). */
    val trust: ((folder: String, then: () -> Unit) -> Unit)? = null,
)

internal class FoldersActions(
    val open: (String) -> Unit,
    val show: (String) -> Unit,
    val hide: (String) -> Unit,
    val pin: (String) -> Unit,
    val unpin: (String) -> Unit,
    val newFolder: () -> Unit,
)

internal class SystemActions(
    val openBuilds: () -> Unit,
    val openMemory: () -> Unit,
    val openSearch: () -> Unit,
    val openConnections: () -> Unit,
    val remember: () -> Unit,
    val checkUpdate: () -> Unit,
    val update: () -> Unit,
)

private fun stateColor(s: FolderState) = when (s) {
    FolderState.NEEDS_YOU -> DeckColors.warn
    FolderState.RUNNING -> DeckColors.ok
    else -> DeckColors.off
}

/** A bordered panel on the theme's surface. */
@Composable
private fun Panel(modifier: Modifier = Modifier, accent: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, shape)
            .border(BorderStroke(1.dp, accent ?: MaterialTheme.colorScheme.outlineVariant), shape),
        content = content,
    )
}

@Composable
private fun Label(text: String) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
}

@Composable
private fun dim() = MaterialTheme.colorScheme.onSurfaceVariant

// ---------------------------------------------------------------------------------------------------------------- Now

/**
 * Now: what needs you first, what just finished and what is running, then the pinned folders, with Home always in
 * reach below. Sessions in hidden folders show here too: hiding a folder only changes the Folders page.
 */
@Composable
internal fun NowPage(
    model: NowModel, state: ClaudeHostUiState, live: LiveSessionsState, toMark: List<LiveSession>?, canPin: Boolean,
    chats: (String) -> List<ClaudeChatInfo>, actions: NowActions, onSeen: (List<LiveSession>) -> Unit, profileId: String,
) {
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f).testTag("claude-now"),
        ) {
            // Always first and empty: a lazy list holds on to its first visible item, so without this an alert arriving
            // above that item would land off screen on a deck that is at its top.
            item(key = "deck/top") {}
            if (state.info?.apiKeyPresent == true) item(key = "deck/api-key-warning") { ApiKeyBanner() }
            item(key = "deck/needs-you") {
                NeedsYouSection(model, state.folders, actions)
                // Marked from inside this item: a lazy list only composes it while it is on screen.
                if (toMark != null) LaunchedEffect(profileId, live.generation) { onSeen(toMark) }
            }
            if (model.finished.isNotEmpty()) item(key = "deck/finished") { FinishedLine(model.finished, actions.dismissFinished) }
            if (model.running.isNotEmpty()) {
                item(key = "deck/running-label") { Label("Running  ${model.running.size}") }
                items(model.running, key = { "running/${it.key}" }) { RunningRow(it, actions) }
            }
            if (canPin) {
                item(key = "deck/fav-label") { Label("Favourites") }
                if (model.favourites.isEmpty()) {
                    item(key = "deck/fav-empty") {
                        Text("Pin a folder from its menu in Folders to keep it here.", fontSize = Body, color = dim(), modifier = Modifier.testTag("fav-empty"))
                    }
                }
                items(model.favourites, key = { "fav/${it.name}" }) { r -> FavouriteRow(r, chats(r.name), actions) }
            }
        }
        if (state.info?.hasAssistant == true) HomeCard(state.info.hasQuickQuestion, actions.openChat)
    }
}

@Composable
private fun ApiKeyBanner() {
    Panel(Modifier.testTag("claude-api-key-warning"), accent = DeckColors.warn) {
        Column(Modifier.padding(16.dp)) {
            Text("⚠ API KEY ON THIS PC", color = DeckColors.warn, fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            // The agent starts Claude without the key, so nothing is billed to it: the warning says how to remove it.
            Text(
                "ANTHROPIC_API_KEY or ANTHROPIC_AUTH_TOKEN is set in the agent's environment. Claude started with it would " +
                    "bill that API key instead of your Claude login. The agent starts Claude without it; remove it from the " +
                    "PC's shell profile so a claude started in a terminal doesn't use it either.",
                fontSize = Body, modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

@Composable
private fun NeedsYouSection(model: NowModel, folders: List<ClaudeFolder>, actions: NowActions) {
    val waiting = model.needsYou
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label(if (waiting.isEmpty()) "Needs you" else "Needs you  ${waiting.size}")
        // A failed check is said so, whatever else is known: never "All clear" on a check that did not happen.
        if (model.status == NowStatus.FAILED) {
            Panel(Modifier.testTag("needs-you-unknown"), accent = DeckColors.bad) {
                Column(Modifier.padding(16.dp)) {
                    Text("Couldn't check the sessions on this PC.", color = DeckColors.bad, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("Nothing here is confirmed until the check works again.", color = dim(), fontSize = Body)
                    OutlinedButton(onClick = actions.retry, modifier = Modifier.padding(top = 8.dp).heightIn(min = 48.dp).testTag("needs-you-retry")) {
                        Text("Try again")
                    }
                }
            }
        }
        if (model.status == NowStatus.CHECKING) Text("Checking this PC…", color = dim(), fontSize = Body, modifier = Modifier.testTag("needs-you-checking"))
        if (model.status == NowStatus.CLEAR) {
            Panel(Modifier.testTag("needs-you-none")) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("✓", color = DeckColors.ok, fontSize = 22.sp, modifier = Modifier.semantics { contentDescription = "All clear" })
                    Column {
                        Text("All clear", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Text("No session is waiting for you.", color = dim(), fontSize = Body)
                    }
                }
            }
        }
        if (waiting.isNotEmpty()) {
            Panel(Modifier.testTag("needs-you"), accent = DeckColors.warn) {
                waiting.forEachIndexed { i, item ->
                    if (i > 0) HorizontalDivider()
                    NeedsYouRow(item, folders, actions)
                }
            }
        }
    }
}

@Composable
private fun NeedsYouRow(item: NeedsYouItem, folders: List<ClaudeFolder>, actions: NowActions) {
    val s = item.session
    val link = s?.let { SessionAlerts.link(it, folders) }
    val now = System.currentTimeMillis() / 1000
    val open = item.folder?.let { f -> Modifier.clickable { actions.openFolder(f) } } ?: Modifier
    Column(Modifier.fillMaxWidth().then(open).padding(16.dp).testTag("needs-you-${s?.sessionId ?: item.key}")) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.padding(top = 5.dp)) { StateDot(DeckColors.warn, "Needs you") }
            Column(Modifier.weight(1f)) {
                Text(item.title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(item.detail, color = DeckColors.warn, fontSize = Body, maxLines = 3)
                val meta = listOfNotNull(item.folder?.takeIf { it != item.title } ?: s?.folder?.takeIf { it != item.title },
                    s?.let { SessionAlerts.waited(it, now) }).joinToString(" · ")
                if (meta.isNotEmpty()) Text(meta, color = dim(), fontSize = Body)
            }
            when {
                s?.run != null -> Button(onClick = { actions.openRun(s.run) }, modifier = Modifier.heightIn(min = 48.dp).testTag("needs-you-run-${s.run}")) { Text("Open build") }
                // The answer is given in the Claude app; this app never types into the session.
                link != null && ExternalLinks.isSafe(link) -> Button(onClick = { ExternalLinks.open(link) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("needs-you-open-${s!!.sessionId}")) { Text("Answer ↗") }
                item.folder != null -> Button(onClick = { actions.openFolder(item.folder) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("needs-you-go-${item.folder}")) { Text("Open") }
            }
        }
        if (s != null && s.run == null && link == null) {
            Text("Not on Remote Control: answer it on the PC.", color = dim(), fontSize = Body, modifier = Modifier.padding(top = 4.dp, start = 24.dp))
        }
    }
}

@Composable
private fun FinishedLine(names: List<String>, dismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("now-finished"), verticalAlignment = Alignment.CenterVertically) {
        StateDot(DeckColors.ok, "Finished")
        Text("${names.size} finished: ${names.joinToString(", ")}", color = dim(), fontSize = Body, modifier = Modifier.weight(1f).padding(start = 12.dp))
        TextButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("now-finished-dismiss")) { Text("Dismiss") }
    }
}

@Composable
private fun RunningRow(r: RunningItem, actions: NowActions) {
    val open: (() -> Unit)? = when {
        r.run != null -> ({ actions.openRun(r.run) })
        r.folder != null -> ({ actions.openFolder(r.folder) })
        else -> null
    }
    Panel(Modifier.testTag("running-${r.key}")) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (open != null) Modifier.clickable(onClick = open) else Modifier).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StateDot(DeckColors.ok, "Running")
            Text(r.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(r.kind, color = dim(), fontFamily = FontFamily.Monospace, fontSize = Body)
        }
    }
}

@Composable
private fun FavouriteRow(r: FolderRow, chats: List<ClaudeChatInfo>, actions: NowActions) {
    val f = r.folder
    val trust = actions.trust?.let { t -> { then: () -> Unit -> t(f.name, then) } }
    val tap = rememberChatTap(f, chats, actions.openChat, { actions.openSessions(f.name) }, trust)
    Panel(Modifier.testTag("fav-${f.name}")) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f).clickable { actions.openFolder(f.name) }.padding(vertical = 8.dp)) {
                Text(f.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(r.state.label, color = stateColor(r.state), fontSize = Body)
            }
            OutlinedButton(onClick = { SpeakNext.on = false; tap() }, enabled = f.trusted || trust != null, modifier = Modifier.heightIn(min = 48.dp).testTag("fav-chat-${f.name}")) { Text("Chat") }
            OutlinedButton(onClick = { SpeakNext.on = true; tap() }, enabled = f.trusted || trust != null, modifier = Modifier.heightIn(min = 48.dp).testTag("fav-speak-${f.name}")) { Text("Speak") }
            TextButton(onClick = { actions.unpin(f.name) }, modifier = Modifier.heightIn(min = 48.dp).testTag("fav-unpin-${f.name}")) { Text("Unpin") }
        }
    }
}

/** Home, always in reach under the list: open it typed or spoken, or ask a quick question. */
@Composable
internal fun HomeCard(hasQuick: Boolean, onChat: (folder: String, target: ChatTarget) -> Unit) {
    Panel(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("home-card")) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Home", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text("Assistant on this PC", color = dim(), fontSize = Body)
            }
            Button(onClick = { SpeakNext.on = false; onChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last) }, modifier = Modifier.heightIn(min = 48.dp).testTag("home-open")) { Text("Open") }
            OutlinedButton(onClick = { SpeakNext.on = true; onChat(ClaudeAssistant.HOME_FOLDER, ChatTarget.Last) }, modifier = Modifier.heightIn(min = 48.dp).testTag("home-speak")) {
                Text("Speak")
            }
            if (hasQuick) {
                OutlinedButton(onClick = { SpeakNext.on = false; onChat(ClaudeAssistant.QUICK_FOLDER, ChatTarget.New) }, modifier = Modifier.heightIn(min = 48.dp).testTag("home-quick")) {
                    Text("Quick question")
                }
            }
        }
    }
}

/**
 * Chat for a folder: the session used last, or a question when there is none to continue (none yet, all archived, or
 * Remote Control running here). Returns the click handler; the question dialog is drawn from here.
 */
@Composable
internal fun rememberChatTap(
    f: ClaudeFolder, chats: List<ClaudeChatInfo>, onChat: (String, ChatTarget) -> Unit, onSessions: () -> Unit,
    trust: ((then: () -> Unit) -> Unit)? = null,
): () -> Unit {
    var asking by remember(f.name) { mutableStateOf(false) }
    var trusting by remember(f.name) { mutableStateOf(false) }
    if (trusting) {
        // A folder Claude has never worked in has no session to choose from: trusting it starts a new one at once.
        TrustFolderDialog(f.name, f.path, onTrust = { trusting = false; trust?.invoke { onChat(f.name, ChatTarget.New) } },
            onDismiss = { trusting = false; SpeakNext.on = false })
    }
    val rcRunning = f.mode != ClaudeMode.IN_APP && f.health != ClaudeHealth.OFFLINE
    if (asking) {
        StartChatDialog(f.name, hasInApp = chats.isNotEmpty(), rcRunning = rcRunning,
            onSessions = { asking = false; onSessions() },
            onNew = { asking = false; onChat(f.name, ChatTarget.New) },
            onTakeOver = { asking = false; onChat(f.name, ChatTarget.TakeOver()) },
            onLast = { asking = false; onChat(f.name, ChatTarget.Last) },
            onDismiss = { asking = false; SpeakNext.on = false })
    }
    return {
        when {
            !f.trusted && trust != null -> trusting = true
            rcRunning || chats.isEmpty() -> asking = true
            else -> onChat(f.name, ChatTarget.Last)
        }
    }
}

// ------------------------------------------------------------------------------------------------------------ Folders

/**
 * Folders: My folders and Hidden, each with its own search. Everything is reachable by scrolling (a lazy list, so a
 * hundred folders cost nothing) as well as by search. Without folder preferences (an older agent) it is one list of
 * every folder, with no Hide, Show or pin.
 */
@Composable
internal fun FoldersPage(split: FolderSplit, editable: Boolean, nowSeconds: Long, nav: DeckNavState, navigator: DeckNavigator, actions: FoldersActions,
    loading: Boolean = false,
) {
    val hidden = editable && nav.tab == FoldersTab.HIDDEN
    val query = if (hidden) nav.hiddenQuery else nav.mineQuery
    val list = DeckFolders.search(if (hidden) split.hidden else split.mine, query)
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (editable) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp).testTag("folders-tabs")) {
                FilterChip(!hidden, { navigator.tab(FoldersTab.MINE) }, label = { Text("My folders ${split.mine.size}", fontSize = Body) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("folders-tab-mine"))
                FilterChip(hidden, { navigator.tab(FoldersTab.HIDDEN) }, label = { Text("Hidden ${split.hidden.size}", fontSize = Body) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("folders-tab-hidden"))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { navigator.query(if (hidden) FoldersTab.HIDDEN else FoldersTab.MINE, it) },
                placeholder = { Text(if (hidden) "Search ${split.hidden.size} hidden folders" else if (editable) "Search my folders" else "Search folders") },
                singleLine = true, modifier = Modifier.weight(1f).testTag("folders-search"),
            )
            if (!hidden) {
                OutlinedButton(onClick = actions.newFolder, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-new-node")) { Text("+ New folder") }
            }
        }
        LazyColumn(
            contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f).testTag("claude-folders"),
        ) {
            if (list.isEmpty()) {
                item(key = "deck/empty") {
                    Text(
                        when {
                            loading -> "Loading your folders…"
                            query.isNotBlank() -> "No folder matches “${query.trim()}”."
                            hidden -> "No hidden folders. Hide a folder from its menu and it moves here."
                            split.hidden.isNotEmpty() -> "No folders in My folders. Show some from Hidden, or add one with + New folder."
                            else -> "No folders in ~/repos yet. Clone one with + New folder."
                        },
                        color = dim(), fontSize = Body, modifier = Modifier.padding(top = 8.dp).testTag(if (loading) "folders-loading" else "folders-empty"),
                    )
                }
            }
            items(list, key = { it.name }) { r -> if (hidden) HiddenRow(r, nowSeconds, actions) else MineRow(r, editable, nowSeconds, actions) }
            if (!hidden && list.isNotEmpty() && editable) {
                item(key = "deck/hint") {
                    Text("Recently used first. Hide a folder from its menu and it moves to Hidden.", color = dim(), fontSize = Body, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun MineRow(r: FolderRow, editable: Boolean, nowSeconds: Long, actions: FoldersActions) {
    var menu by remember { mutableStateOf(false) }
    val meta = listOfNotNull(r.state.label, DeckFolders.sessionsText(r.sessions), DeckFolders.ago(r.lastUsed, nowSeconds)).joinToString(" · ")
    Panel(Modifier.testTag("folder-${r.name}"), accent = if (r.state == FolderState.NEEDS_YOU) DeckColors.warn else null) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable { actions.open(r.name) }.padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StateDot(stateColor(r.state), r.state.label)
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(r.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(meta, color = if (r.state == FolderState.NEEDS_YOU) DeckColors.warn else dim(), fontSize = Body, modifier = Modifier.testTag("folder-meta-${r.name}"))
            }
            if (r.pinned) Text("★ Pinned", color = MaterialTheme.colorScheme.primary, fontSize = Body, modifier = Modifier.testTag("pinned-${r.name}"))
            if (editable) {
                Box {
                    OutlinedButton(onClick = { menu = true }, modifier = Modifier.heightIn(min = 48.dp).testTag("folder-menu-${r.name}")) { Text("⋮", fontSize = 18.sp) }
                    androidx.compose.material3.DropdownMenu(menu, { menu = false }) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(if (r.pinned) "Unpin folder" else "Pin folder", fontSize = 15.sp) },
                            onClick = { menu = false; if (r.pinned) actions.unpin(r.name) else actions.pin(r.name) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag(if (r.pinned) "unpin-${r.name}" else "pin-${r.name}"),
                        )
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text("Hide folder", fontSize = 15.sp) }, onClick = { menu = false; actions.hide(r.name) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("hide-${r.name}"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HiddenRow(r: FolderRow, nowSeconds: Long, actions: FoldersActions) {
    val used = DeckFolders.ago(r.lastUsed, nowSeconds)
    Panel(Modifier.testTag("folder-${r.name}")) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable { actions.open(r.name) }.padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(r.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (used == null) "Not used yet" else "Last used $used", color = dim(), fontSize = Body)
            }
            OutlinedButton(onClick = { actions.show(r.name) }, modifier = Modifier.heightIn(min = 48.dp).testTag("show-${r.name}")) { Text("Show") }
        }
    }
}

/** New or cloned folder: the form behind the Folders page's + New folder. */
@Composable
internal fun NewFolderDialog(state: ClaudeHostUiState, onCreate: (value: String, clone: Boolean) -> Unit, onDismiss: () -> Unit) {
    var clone by remember { mutableStateOf(true) }
    var value by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("claude-new-dialog"),
        title = { Text("New folder") },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(clone, { clone = true }, label = { Text("Clone repo") }, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-kind-clone"))
                    FilterChip(!clone, { clone = false }, label = { Text("New folder") }, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-kind-new"))
                }
                OutlinedTextField(
                    value, { value = it }, singleLine = true,
                    label = { Text(if (clone) "GitHub repository" else "Folder name") },
                    placeholder = { Text(if (clone) "owner/repo" else "folder-name") },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("claude-create-input"),
                )
                Text(
                    if (clone) "GitHub owner/repo, or its https:// or git@ URL. Cloned into ~/repos over the PC's SSH key."
                    else "Letters, numbers, - _ . : creates ~/repos/<name> with git init.",
                    fontSize = Body, modifier = Modifier.padding(top = 4.dp),
                )
                state.createError?.let {
                    Text("ERR: $it", color = DeckColors.bad, fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.padding(top = 8.dp).testTag("claude-create-output"))
                }
                state.createOutput?.let {
                    Text(it, color = DeckColors.ok, fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.padding(top = 8.dp).testTag("claude-create-output"))
                }
            }
        },
        confirmButton = {
            Button(onClick = { onCreate(value, clone) }, enabled = value.isNotBlank() && !state.creating, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-create")) {
                Text(if (state.creating) (if (clone) "Cloning…" else "Creating…") else if (clone) "Clone" else "Create")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-new-close")) { Text("Close") } },
    )
}

// ------------------------------------------------------------------------------------------------------ Folder opened

/** An opened folder: what needs you, Chat, then the details (sessions, Remote Control, feed, disk). */
@Composable
internal fun FolderPage(
    row: FolderRow, state: ClaudeHostUiState, live: LiveSessionsState, controller: ClaudeHostController,
    onChat: (String, ChatTarget) -> Unit, editable: Boolean, nowSeconds: Long,
) {
    val f = row.folder
    val busy = f.name in state.busy
    val hasChat = state.info?.hasChat == true
    val hasSessions = state.info?.hasSessions == true
    val legacy = hasChat && !hasSessions
    val legacyInApp = legacy && f.mode == ClaudeMode.IN_APP
    val chats = state.chats[f.name].orEmpty().filter { !it.archived && !it.movedToRemoteControl }
    val disk = state.stats?.disk(f.name)
    val usage = state.stats?.session(f.name)
    var feedOpen by remember(f.name) { mutableStateOf(false) }
    var diskOpen by remember(f.name) { mutableStateOf(false) }
    val showFeed = feedOpen || f.health == ClaudeHealth.INPUT_REQUIRED
    // The trust question is asked on the click (sessions agents only: the older in-app mode switch checks trust itself).
    val canTrust = state.info?.hasTrust == true && hasSessions
    val tap = rememberChatTap(f, chats, onChat, { controller.sessions.show(f.name) },
        if (canTrust) ({ then -> controller.trust(f.name, then) }) else null)
    val chatClick: () -> Unit = if (legacy) ({ onChat(f.name, ChatTarget.Last) }) else tap
    val canChat = (hasSessions || legacyInApp) && !busy && (f.trusted || canTrust)
    val waiting = live.needsYou.filter { it.folder == f.name && it.run == null }
    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.testTag("claude-folder-open"),
    ) {
        item(key = "state") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StateDot(stateColor(row.state), row.state.label)
                Text(if (legacyInApp) "Chat here · ${f.path.replace(Regex("^/home/[^/]+"), "~")}" else f.detail.ifBlank { f.path },
                    color = dim(), fontSize = Body, modifier = Modifier.weight(1f))
                Text(if (busy) "WORKING" else if (legacyInApp) "IN-APP" else f.health.label.uppercase(),
                    color = if (busy) Color.Unspecified else DeckColors.of(f.health), fontFamily = FontFamily.Monospace, fontSize = Body,
                    modifier = Modifier.testTag("health-${f.name}"))
            }
        }
        if (f.health == ClaudeHealth.INPUT_REQUIRED || waiting.isNotEmpty()) item(key = "needs-you") { WaitingCard(f, waiting, state.folders, busy, controller) }
        if (legacy) item(key = "mode") { ModeSwitch(f, busy, controller) { new -> onChat(f.name, if (new) ChatTarget.New else ChatTarget.Last) } }
        if (hasSessions || legacyInApp) {
            item(key = "chat") {
                if (!f.trusted) {
                    Text(if (canTrust) "Claude hasn't worked in this folder yet: Chat or Speak asks whether you trust it first."
                        else "To chat here, open Claude in this folder once on the PC and accept its trust question.", color = dim(), fontSize = Body,
                        modifier = Modifier.padding(bottom = 8.dp).testTag("inapp-untrusted-${f.name}"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { SpeakNext.on = false; chatClick() }, enabled = canChat, modifier = Modifier.heightIn(min = 48.dp).testTag("chat-${f.name}")) { Text("Chat") }
                    // Speak: the same chat, with Windows listening and talking (Android's Speak button).
                    OutlinedButton(onClick = { SpeakNext.on = true; chatClick() }, enabled = canChat, modifier = Modifier.heightIn(min = 48.dp).testTag("speak-${f.name}")) {
                        Text("Speak")
                    }
                }
            }
        }
        item(key = "details-label") { Label("Details") }
        item(key = "details") {
            Panel {
                var first = true
                if (hasSessions) {
                    val latest = chats.maxByOrNull { it.updated }
                    DetailRow("Sessions", first, "sessions-${f.name}", onClick = { controller.sessions.show(f.name) }, trailingText = "Open") {
                        Text(DeckFolders.chatsSummary(chats.size, chats.count { it.busy }, latest?.title), color = dim(), fontSize = Body,
                            modifier = Modifier.testTag("inapp-${f.name}"))
                    }
                    first = false
                }
                if (!legacyInApp) {
                    DetailRow("Remote Control", first, "rc-${f.name}", onClick = null, trailing = {
                        if (f.health == ClaudeHealth.OFFLINE) {
                            Button(onClick = { controller.start(f.name) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("start-${f.name}")) { Text("Start") }
                        } else {
                            OutlinedButton(onClick = { controller.stop(f.name) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("stop-${f.name}")) { Text("Stop") }
                        }
                    }) {
                        Text(if (f.health == ClaudeHealth.OFFLINE) "Not running" else "Running", color = if (f.health == ClaudeHealth.OFFLINE) dim() else DeckColors.ok, fontSize = Body)
                        val link = f.link
                        if (f.health == ClaudeHealth.ONLINE && link != null && ExternalLinks.isSafe(link)) {
                            TextButton(onClick = { ExternalLinks.open(link) }, modifier = Modifier.heightIn(min = 48.dp).testTag("open-${f.name}")) {
                                Text(if (f.linkOpensSession) "Open session ↗" else "New session +")
                            }
                        }
                    }
                    first = false
                }
                if (f.screen.isNotBlank()) {
                    DetailRow("Terminal feed", first, "feed-toggle-${f.name}", onClick = { feedOpen = !feedOpen }, trailingText = if (showFeed) "Hide" else "Show") {
                        Text(f.screen.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty(), color = dim(), fontSize = Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    first = false
                }
                disk?.let { d ->
                    DetailRow("Disk and worktrees", first, "disk-${f.name}", onClick = if (d.worktrees.isNotEmpty()) ({ diskOpen = !diskOpen }) else null,
                        trailingText = if (d.worktrees.isNotEmpty()) (if (diskOpen) "Hide" else "Show") else null) {
                        Text(ClaudeStatsFormat.disk(d) + (if (d.needsCleanup) " · clean up?" else ""), color = if (d.needsCleanup) DeckColors.warn else dim(), fontSize = Body)
                    }
                    first = false
                }
            }
        }
        if (showFeed && f.screen.isNotBlank()) item(key = "feed") { Feed(f.screen, Color(0xFFBFEFFF), "feed-${f.name}") }
        if (diskOpen && disk != null) {
            item(key = "worktrees") {
                Column(Modifier.testTag("worktrees-${f.name}")) {
                    disk.worktrees.sortedByDescending { it.sizeBytes }.forEach { w ->
                        Text(ClaudeStatsFormat.worktree(w), color = if (w.prunable) DeckColors.warn else Color.Unspecified, fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp, maxLines = 1, modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
        }
        if (usage != null && f.health != ClaudeHealth.OFFLINE) {
            item(key = "stats") { Text(ClaudeStatsFormat.session(usage), color = dim(), fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.testTag("stats-${f.name}")) }
        }
        if (busy) item(key = "busy") { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
        state.output[f.name]?.takeIf { it.isNotBlank() }?.let { out -> item(key = "output") { Feed(out, Color(0xFFD7FFE9), "output-${f.name}") } }
    }
}

@Composable
private fun DetailRow(
    title: String, first: Boolean, tag: String, onClick: (() -> Unit)?, trailingText: String? = null,
    trailing: (@Composable () -> Unit)? = null, body: @Composable () -> Unit,
) {
    if (!first) HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 6.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            body()
        }
        trailing?.invoke()
        if (trailing == null && trailingText != null) Text(trailingText, color = MaterialTheme.colorScheme.primary, fontSize = Body)
    }
}

/** A folder asking for an answer: why, and the keys to answer with (the answer itself is read from the feed). */
@Composable
private fun WaitingCard(f: ClaudeFolder, waiting: List<LiveSession>, folders: List<ClaudeFolder>, busy: Boolean, controller: ClaudeHostController) {
    val now = System.currentTimeMillis() / 1000
    Panel(accent = DeckColors.warn) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StateDot(DeckColors.warn, "Needs you")
                Text("Waiting for your answer", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
            waiting.forEach { s ->
                val link = SessionAlerts.link(s, folders)
                Text((s.reason?.label ?: "Waiting") + (s.question?.let { " · $it" } ?: ""), color = DeckColors.warn, fontSize = Body,
                    modifier = Modifier.padding(top = 6.dp).testTag("folder-waiting-${s.sessionId}"))
                SessionAlerts.waited(s, now)?.let { Text(it, color = dim(), fontSize = Body) }
                if (link != null && ExternalLinks.isSafe(link)) {
                    Button(onClick = { ExternalLinks.open(link) }, modifier = Modifier.padding(top = 6.dp).heightIn(min = 48.dp).testTag("folder-answer-${s.sessionId}")) { Text("Answer in Claude ↗") }
                }
            }
            if (f.health == ClaudeHealth.INPUT_REQUIRED) {
                Text("Read the terminal feed below, then answer:", color = DeckColors.warn, fontSize = Body, modifier = Modifier.padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    ClaudeKey.entries.forEach { k ->
                        OutlinedButton(onClick = { controller.sendKey(f.name, k) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("key-${k.wire}-${f.name}")) { Text(k.label) }
                    }
                }
            }
        }
    }
}

/** Remote Control | In-app (agents before 1.4.0), with the confirmation before a conversation moves. */
@Composable
private fun ModeSwitch(f: ClaudeFolder, busy: Boolean, controller: ClaudeHostController, onChat: (new: Boolean) -> Unit) {
    var asking by remember(f.name) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(ClaudeMode.REMOTE_CONTROL to "Remote Control", ClaudeMode.IN_APP to "In-app").forEach { (mode, label) ->
            FilterChip(f.mode == mode, { if (!busy && f.mode != mode) asking = true }, label = { Text(label, fontSize = Body) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("mode-${mode.wire}-${f.name}"))
        }
    }
    if (asking) {
        val toApp = f.mode == ClaudeMode.REMOTE_CONTROL
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(if (toApp) "Move this conversation into the app?" else "Move this conversation back to Remote Control?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (toApp) {
                        Text("1. Remote Control stops for ${f.name}. The Claude app will show it as ended.")
                        Text("2. The same conversation continues here, in chat.")
                    } else {
                        Text("1. Chats in this app stop for ${f.name}; their history stays here.")
                        Text("2. Remote Control starts and continues the same conversation in the Claude app.")
                    }
                    Text("Model, effort and permission mode are set in the Claude app.", fontSize = Body)
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        asking = false
                        if (toApp) controller.setMode(f.name, ClaudeMode.IN_APP) { onChat(false) }
                        else controller.setMode(f.name, ClaudeMode.REMOTE_CONTROL)
                    }, modifier = Modifier.testTag("mode-confirm-${f.name}")) { Text(if (toApp) "Switch to in-app" else "Switch to Remote Control") }
                    if (toApp) {
                        TextButton(onClick = { asking = false; controller.setMode(f.name, ClaudeMode.IN_APP) { onChat(true) } },
                            modifier = Modifier.testTag("mode-new-${f.name}")) { Text("Start a new conversation instead") }
                    }
                    TextButton(onClick = { asking = false }) { Text("Cancel") }
                }
            },
        )
    }
}

@Composable
private fun Feed(text: String, color: Color, tag: String) {
    Box(
        Modifier.fillMaxWidth().padding(top = 10.dp).heightIn(max = 280.dp)
            // Stays a dark terminal in both themes, as the text colours are made for it.
            .background(DeckColors.feed, RoundedCornerShape(4.dp)).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp),
    ) {
        Text(text, color = color, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.testTag(tag))
    }
}

// -------------------------------------------------------------------------------------------------------------- System

/** System: the PC's health, Claude use, the tools (Builds, Memory, Search, Connections) and the agent itself. */
@Composable
internal fun SystemPage(profile: ServerProfile, state: ClaudeHostUiState, connections: AssistantStatus?, runningBuilds: Int, actions: SystemActions, savedNote: String? = null) {
    val info = state.info
    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.testTag("claude-system"),
    ) {
        item(key = "deck/top") {}
        state.stats?.let { s ->
            item(key = "deck/health-label") { Label("PC health") }
            item(key = "deck/health") { HostHealth(s) }
        }
        state.usage?.let { u ->
            item(key = "deck/usage-label") { Label("Claude use") }
            item(key = "deck/usage") { UsageCard(u) }
        }
        if (info != null && (info.hasRuns || info.hasMemory || info.hasSearch || info.hasAssistant)) {
            item(key = "deck/tools") {
                Panel {
                    var first = true
                    if (info.hasRuns) {
                        ToolRow("Builds", if (runningBuilds > 0) "$runningBuilds running" else "Specs to approve, and builds", first, "open-builds", actions.openBuilds)
                        first = false
                    }
                    if (info.hasMemory) {
                        ToolRow("Memory", "Long-term notes Claude sessions on this PC can read", first, "open-memory", actions.openMemory) {
                            TextButton(onClick = actions.remember, modifier = Modifier.heightIn(min = 48.dp).testTag("remember-this")) { Text("Remember this") }
                        }
                        // Outside the clickable row, whose merged semantics would hide this tag.
                        savedNote?.let { Text(it, color = DeckColors.ok, fontSize = Body, modifier = Modifier.padding(start = 16.dp, bottom = 8.dp).testTag("memory-saved-note")) }
                        first = false
                    }
                    if (info.hasSearch) {
                        ToolRow("Search", "Across folders and memory", first, "open-search", actions.openSearch)
                        first = false
                    }
                    if (info.hasAssistant) {
                        val failed = connections?.connections.orEmpty().count { it.state == ConnectionState.FAILED }
                        val total = connections?.connections.orEmpty().size
                        val problem = connections?.error != null || connections?.connectionsError != null
                        ToolRow("Connections", when {
                            connections == null -> "Home's servers"
                            failed > 0 -> "$failed failed · $total servers"
                            problem -> "Needs a look"
                            total == 0 -> "No servers yet"
                            else -> "$total server${if (total == 1) "" else "s"}"
                        }, first, "home-connections", actions.openConnections, bad = failed > 0 || problem)
                    }
                }
            }
        }
        if (info != null) {
            item(key = "deck/agent-label") { Label("Agent") }
            item(key = "deck/agent") { AgentCard(profile, state, actions) }
        }
    }
}

@Composable
private fun ToolRow(title: String, sub: String, first: Boolean, tag: String, onClick: () -> Unit, bad: Boolean = false, trailing: (@Composable () -> Unit)? = null) {
    if (!first) HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 6.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(sub, color = if (bad) DeckColors.bad else dim(), fontSize = Body)
        }
        trailing?.invoke()
        Text("›", fontSize = 22.sp, color = dim(), modifier = Modifier.semantics { contentDescription = "Open $title" })
    }
}

@Composable
private fun HostHealth(stats: ClaudeStats) {
    val h = stats.host
    Panel(Modifier.testTag("host-health")) {
        Column(Modifier.padding(16.dp)) {
            Meter("CPU", h.cpuFraction, "cpu",
                "${ClaudeStatsFormat.percent(h.cpuPercent)} · ${h.cores} cores" +
                    (h.load.takeIf { it.size == 3 }?.let { l -> " · load " + l.joinToString(" ") { String.format(Locale.US, "%.2f", it) } } ?: ""))
            Meter("RAM", h.memFraction, "ram",
                "${ClaudeStatsFormat.bytes(h.memUsedBytes)} of ${ClaudeStatsFormat.bytes(h.memTotalBytes)} · " +
                    "${ClaudeStatsFormat.bytes(h.memAvailableBytes)} free" + (if (h.swapUsedBytes > 0) " · swap ${ClaudeStatsFormat.bytes(h.swapUsedBytes)}" else ""))
            Meter("DISK", h.diskFraction, "disk",
                "${ClaudeStatsFormat.bytes(h.diskUsedBytes)} of ${ClaudeStatsFormat.bytes(h.diskTotalBytes)} · " +
                    "${ClaudeStatsFormat.bytes(h.diskFreeBytes)} free · ${h.diskPath}")
            h.uptimeSeconds?.let { up ->
                val since = h.bootTime?.let { t ->
                    " · since " + DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault()).format(Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault()))
                } ?: ""
                Text("PC up ${ClaudeStatsFormat.duration(up)}$since", fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.padding(top = 10.dp).testTag("host-uptime"))
            }
            if (stats.folders.isNotEmpty()) {
                val trees = stats.folders.sumOf { it.worktrees.size }
                Text(
                    "Folders ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.sizeBytes })}" +
                        (if (trees > 0) " · worktrees ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.worktreesBytes })} in $trees" else ""),
                    color = if (stats.folders.any { it.needsCleanup }) DeckColors.warn else Color.Unspecified,
                    fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.padding(top = 4.dp).testTag("host-folders"),
                )
            }
            val headroom = stats.headroom
            val average = stats.averageSessionMemory
            Text(
                if (headroom == null || average == null) "No sessions running."
                else "${stats.sessions.size} running · room for ~$headroom more at ${ClaudeStatsFormat.bytes(average)} each (by RAM)",
                color = if (headroom != null && headroom < 2) DeckColors.warn else Color.Unspecified,
                fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.padding(top = 4.dp).testTag("host-headroom"),
            )
        }
    }
}

@Composable
private fun Meter(label: String, fraction: Float, tag: String, detail: String) {
    val color = when (Pressure.of(fraction)) {
        Pressure.OK -> MaterialTheme.colorScheme.primary
        Pressure.HIGH -> DeckColors.warn
        Pressure.CRITICAL -> DeckColors.bad
    }
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontFamily = FontFamily.Monospace, fontSize = Body, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(56.dp))
            LinearProgressIndicator(progress = { fraction }, color = color, modifier = Modifier.weight(1f).testTag("meter-$tag"))
        }
        Text(detail, fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.padding(top = 3.dp).testTag("meter-$tag-detail"))
    }
}

@Composable
private fun AgentCard(profile: ServerProfile, state: ClaudeHostUiState, actions: SystemActions) {
    val info = state.info ?: return
    Panel {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${profile.host}:${profile.port}", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(end = 10.dp))
                Text(if (state.needsPairing) "NOT PAIRED" else "PAIRED", color = if (state.needsPairing) DeckColors.bad else DeckColors.ok,
                    fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.testTag("claude-paired"))
            }
            Text("Agent ${info.agentVersion} · API v${info.apiVersion}", color = dim(), fontSize = Body, modifier = Modifier.padding(top = 4.dp).testTag("claude-agent-version"))
            state.defaults?.let { d ->
                // Informational only: the Claude app sets permission mode, model and effort per session.
                Text("New sessions: model ${prettyModels[d.model] ?: d.model} · effort ${d.effort}", fontFamily = FontFamily.Monospace, fontSize = Body,
                    modifier = Modifier.testTag("claude-defaults"))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                val update = state.update
                if (update?.available == true) {
                    Button(onClick = actions.update, enabled = !state.updating, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-update")) {
                        Text(if (state.updating) "Updating…" else "Update to ${update.latest}")
                    }
                } else {
                    OutlinedButton(onClick = actions.checkUpdate, enabled = !state.updating, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-check-update")) {
                        Text(if (state.updating) "Restarting…" else "Check for agent update")
                    }
                }
            }
            state.updateStatus?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = Body, modifier = Modifier.padding(top = 8.dp).testTag("claude-update-status")) }
        }
    }
}

/**
 * Which button led to the chat that opens next: Speak opens it in speak mode, Chat typed. The deck's chat paths (the
 * "which session?" question, the sessions list) stay one route this way; the PC screen clears it on entry.
 */
internal object SpeakNext {
    @Volatile
    var on = false

    fun take(): Boolean = on.also { on = false }
}
