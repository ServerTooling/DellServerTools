package com.lilayam.dellservertools.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.alerts.NeedsYouNotifier
import com.lilayam.dellservertools.core.claude.ChatTarget
import com.lilayam.dellservertools.core.claude.ClaudeFolder
import com.lilayam.dellservertools.core.claude.DeckFolders
import com.lilayam.dellservertools.core.claude.FolderRow
import com.lilayam.dellservertools.core.claude.LiveSession
import com.lilayam.dellservertools.core.claude.NeedsYouItem
import com.lilayam.dellservertools.core.claude.NowModel
import com.lilayam.dellservertools.core.claude.NowStatus
import com.lilayam.dellservertools.core.claude.RunningItem
import com.lilayam.dellservertools.core.claude.SessionAlerts
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.SectionLabel
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.core.claude.ClaudeAssistant

/** What the Now page needs from the screen that hosts it. */
internal class NowActions(
    val openFolder: (String) -> Unit,
    val openRun: (String) -> Unit,
    val openChat: (folder: String, speak: Boolean, target: ChatTarget) -> Unit,
    val openSessions: (String) -> Unit,
    val retry: () -> Unit,
    val dismissFinished: () -> Unit,
    val unpin: (String) -> Unit,
    /** Answers Claude's trust question for a folder, then runs the callback; null when the agent can't (no `trust`). */
    val trust: ((folder: String, then: () -> Unit) -> Unit)? = null,
)

/**
 * Now: what needs you first, what just finished and what is running, then the pinned folders, with Home always in
 * reach below. Sessions in hidden folders show here too: hiding a folder only changes the Folders page.
 */
@Composable
internal fun NowPage(
    profileId: String,
    model: NowModel,
    folders: List<ClaudeFolder>,
    apiKeyPresent: Boolean,
    canPin: Boolean,
    chats: (String) -> List<com.lilayam.dellservertools.core.claude.ClaudeChatInfo>,
    hasAssistant: Boolean,
    hasQuick: Boolean,
    generation: Long,
    toMark: List<LiveSession>?,
    actions: NowActions,
) {
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, top = 2.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f).testTag("claude-now"),
        ) {
            // Always first and empty: a lazy list holds on to its first visible item, so without this an alert arriving
            // above that item would land off screen on a deck that is at its top.
            item(key = "deck/top") {}
            if (apiKeyPresent) item(key = "deck/api-key-warning") { ApiKeyBanner() }
            item(key = "deck/needs-you") {
                NeedsYouSection(model, folders, actions)
                // Marked from inside this item: a lazy list only composes it while it is on screen.
                if (toMark != null) {
                    val context = LocalContext.current
                    LaunchedEffect(profileId, generation) {
                        NeedsYouNotifier(context.applicationContext).seen(profileId, toMark)
                    }
                }
            }
            if (model.finished.isNotEmpty()) item(key = "deck/finished") { FinishedLine(model.finished, actions.dismissFinished) }
            if (model.running.isNotEmpty()) {
                item(key = "deck/running-label") { SectionLabel("Running  ${model.running.size}") }
                items(model.running, key = { "running/${it.key}" }) { RunningRow(it, actions) }
            }
            if (canPin) {
                item(key = "deck/fav-label") { FavouritesHeader(model.favourites.isNotEmpty()) }
                if (model.favourites.isEmpty()) {
                    item(key = "deck/fav-empty") {
                        Text("Pin a folder from its menu in Folders to keep it here.", color = Deck.dim, fontSize = BodySp,
                            modifier = Modifier.testTag("fav-empty"))
                    }
                }
                items(model.favourites, key = { "fav/${it.name}" }) { r -> FavouriteRow(r, chats(r.name), actions) }
            }
            item(key = "deck/footer") {
                Text(
                    "Tailnet only · owner-locked · paired".uppercase(),
                    color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp, letterSpacing = 2.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
        }
        if (hasAssistant) HomeCard(hasQuick, actions.openChat)
    }
}

@Composable
private fun ApiKeyBanner() {
    val c = Blueprint.colors
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.warnBg, shape)
            .border(1.dp, c.warn, shape)
            .padding(16.dp)
            .testTag("claude-api-key-warning"),
    ) {
        Text("⚠ API KEY ON THIS PC", color = c.warnText, fontFamily = Deck.mono, fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
        // The agent starts Claude without the key, so nothing is billed to it: the warning says how to remove it.
        Text(
            "ANTHROPIC_API_KEY or ANTHROPIC_AUTH_TOKEN is set in the agent's environment. Claude started with it would " +
                "bill that API key instead of your Claude login. The agent starts Claude without it; remove it from the " +
                "PC's shell profile so a claude started in a terminal doesn't use it either.",
            color = c.text, fontSize = BodySp, modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun NeedsYouSection(model: NowModel, folders: List<ClaudeFolder>, actions: NowActions) {
    val c = Deck
    val shape = RoundedCornerShape(8.dp)
    val waiting = model.needsYou
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(if (waiting.isEmpty()) "Needs you" else "Needs you  ${waiting.size}")
        // A failed check is said so, whatever else is known: never "All clear" on a check that did not happen.
        if (model.status == NowStatus.FAILED) {
            Column(
                Modifier.fillMaxWidth().background(c.panel, shape).border(1.dp, c.down, shape).padding(16.dp)
                    .testTag("needs-you-unknown"),
            ) {
                Text("Couldn't check the sessions on this PC.", color = c.downText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("Nothing here is confirmed until the check works again.", color = c.dim, fontSize = BodySp,
                    modifier = Modifier.padding(top = 2.dp))
                OutlinedButton(onClick = actions.retry, modifier = Modifier.padding(top = 8.dp).heightIn(min = 48.dp).testTag("needs-you-retry")) {
                    Text("Try again")
                }
            }
        }
        if (model.status == NowStatus.CHECKING) {
            Text("Checking this PC…", color = c.dim, fontSize = BodySp, modifier = Modifier.testTag("needs-you-checking"))
        }
        if (model.status == NowStatus.CLEAR) {
            Row(
                Modifier.fillMaxWidth().background(c.panel, shape).border(1.dp, c.edge, shape).padding(16.dp).testTag("needs-you-none"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Filled.Check, null, tint = c.okText)
                Column {
                    Text("All clear", color = c.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text("No session is waiting for you.", color = c.dim, fontSize = BodySp)
                }
            }
        }
        if (waiting.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().background(c.panel, shape).border(1.dp, c.wait, shape).testTag("needs-you"),
            ) {
                waiting.forEachIndexed { i, item -> NeedsYouRow(item, folders, i > 0, actions) }
            }
        }
    }
}

@Composable
private fun NeedsYouRow(item: NeedsYouItem, folders: List<ClaudeFolder>, divider: Boolean, actions: NowActions) {
    val c = Deck
    val uri = LocalUriHandler.current
    val s = item.session
    val link = s?.let { SessionAlerts.link(it, folders) }
    val now = System.currentTimeMillis() / 1000
    val open = item.folder?.let { f -> Modifier.clickable { actions.openFolder(f) } } ?: Modifier
    Column(Modifier.fillMaxWidth().then(open).padding(16.dp).testTag("needs-you-${s?.sessionId ?: item.key}")) {
        if (divider) androidx.compose.material3.HorizontalDivider(color = c.edge, modifier = Modifier.padding(bottom = 12.dp))
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StateDot(c.wait, "Needs you", Modifier.padding(top = 5.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(item.detail, color = c.waitText, fontSize = BodySp, maxLines = 3)
                val meta = listOfNotNull(item.folder?.takeIf { it != item.title } ?: s?.folder?.takeIf { it != item.title },
                    s?.let { SessionAlerts.waited(it, now) }).joinToString(" · ")
                if (meta.isNotEmpty()) Text(meta, color = c.dim, fontSize = BodySp)
            }
            when {
                s?.run != null -> Button(onClick = { actions.openRun(s.run) }, modifier = Modifier.heightIn(min = 48.dp).testTag("needs-you-run-${s.run}")) {
                    Text("Open build")
                }
                link != null -> Button(
                    // The answer is given in the Claude app; this app never types into the session.
                    onClick = { uri.openUri(link) }, modifier = Modifier.heightIn(min = 48.dp).testTag("needs-you-open-${s!!.sessionId}"),
                ) { Text("Answer") }
                item.folder != null -> Button(
                    onClick = { actions.openFolder(item.folder) }, modifier = Modifier.heightIn(min = 48.dp).testTag("needs-you-go-${item.folder}"),
                ) { Text("Open") }
            }
        }
        if (s != null && s.run == null && link == null) {
            Text("Not on Remote Control: answer it on the PC.", color = c.dim, fontSize = BodySp, modifier = Modifier.padding(top = 4.dp, start = 24.dp))
        }
    }
}

@Composable
private fun FinishedLine(names: List<String>, dismiss: () -> Unit) {
    val c = Deck
    Row(Modifier.fillMaxWidth().testTag("now-finished"), verticalAlignment = Alignment.CenterVertically) {
        StateDot(c.ok, "Finished")
        Text(
            "${names.size} finished: ${names.joinToString(", ")}", color = c.dim, fontSize = BodySp,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
        IconButton(onClick = dismiss, modifier = Modifier.testTag("now-finished-dismiss")) { Icon(Icons.Filled.Close, "Dismiss the finished list", tint = c.dim) }
    }
}

@Composable
private fun RunningRow(r: RunningItem, actions: NowActions) {
    val c = Deck
    val shape = RoundedCornerShape(8.dp)
    val open: (() -> Unit)? = when {
        r.run != null -> ({ actions.openRun(r.run) })
        r.folder != null -> ({ actions.openFolder(r.folder) })
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).background(c.panel, shape).border(1.dp, c.edge, shape)
            .then(if (open != null) Modifier.clickable(onClick = open) else Modifier)
            .padding(horizontal = 16.dp, vertical = 8.dp).testTag("running-${r.key}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StateDot(c.ok, "Running")
        Text(r.name, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text(r.kind, color = c.dim, fontFamily = c.mono, fontSize = BodySp)
    }
}

@Composable
private fun FavouritesHeader(any: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { SectionLabel("Favourites") }
    }
}

@Composable
private fun FavouriteRow(r: FolderRow, chats: List<com.lilayam.dellservertools.core.claude.ClaudeChatInfo>, actions: NowActions) {
    val c = Deck
    val shape = RoundedCornerShape(8.dp)
    val f = r.folder
    val trust = actions.trust?.let { t -> { then: () -> Unit -> t(f.name, then) } }
    val tap = rememberChatTap(f, chats, actions.openChat, { actions.openSessions(f.name) }, trust)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).background(c.panel, shape).border(1.dp, c.edge, shape)
            .padding(start = 16.dp, end = 8.dp).testTag("fav-${f.name}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f).clickable { actions.openFolder(f.name) }.padding(vertical = 8.dp)) {
            Text(f.name, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(r.state.label, color = c.textOf(r.state), fontSize = BodySp)
        }
        TextButton(onClick = { tap(false) }, enabled = f.trusted || trust != null, modifier = Modifier.heightIn(min = 48.dp).testTag("fav-chat-${f.name}")) {
            Text("Chat", color = c.text, fontSize = 15.sp)
        }
        IconButton(onClick = { tap(true) }, enabled = f.trusted || trust != null, modifier = Modifier.testTag("fav-speak-${f.name}")) {
            Icon(Icons.Filled.Mic, "Speak with ${f.name}", tint = c.text)
        }
        IconButton(onClick = { actions.unpin(f.name) }, modifier = Modifier.testTag("fav-unpin-${f.name}")) {
            Icon(Icons.Filled.Close, "Unpin ${f.name}", tint = c.dim)
        }
    }
}

/** Home, always in reach under the list: open it, speak to it, or ask a quick question. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeCard(hasQuick: Boolean, onChat: (folder: String, speak: Boolean, target: ChatTarget) -> Unit) {
    val c = Deck
    val shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
    Column(
        Modifier.fillMaxWidth().background(c.panel, shape).border(1.dp, c.edge, shape).padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("home-card"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Home", color = c.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text("Assistant on this PC", color = c.dim, fontSize = BodySp)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 8.dp)) {
            OutlinedButton(onClick = { onChat(ClaudeAssistant.HOME_FOLDER, false, ChatTarget.Last) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("home-open")) { Text("Open") }
            Button(onClick = { onChat(ClaudeAssistant.HOME_FOLDER, true, ChatTarget.Last) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("home-speak")) {
                Icon(Icons.Filled.Mic, null)
                Text("Speak", modifier = Modifier.padding(start = 6.dp))
            }
            if (hasQuick) {
                OutlinedButton(onClick = { onChat(ClaudeAssistant.QUICK_FOLDER, false, ChatTarget.New) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("home-quick")) { Text("Quick question") }
            }
        }
    }
}

/**
 * Chat and Speak for a folder: the session used last, or a question when there is none to continue (none yet, all
 * archived, or Remote Control running here). Returns the tap handler; the question dialog is drawn from here.
 */
@Composable
internal fun rememberChatTap(
    f: ClaudeFolder,
    chats: List<com.lilayam.dellservertools.core.claude.ClaudeChatInfo>,
    onChat: (folder: String, speak: Boolean, target: ChatTarget) -> Unit,
    onSessions: () -> Unit,
    trust: ((then: () -> Unit) -> Unit)? = null,
): (speak: Boolean) -> Unit {
    var asking by remember(f.name) { mutableStateOf<Boolean?>(null) }  // speak, while the dialog is up
    var trusting by remember(f.name) { mutableStateOf<Boolean?>(null) }  // speak, while the trust question is up
    trusting?.let { speak ->
        // A folder Claude has never worked in has no session to choose from: trusting it starts a new one at once.
        TrustFolderDialog(f.name, f.path, onTrust = { trusting = null; trust?.invoke { onChat(f.name, speak, ChatTarget.New) } },
            onDismiss = { trusting = null })
    }
    val rcRunning = f.mode != com.lilayam.dellservertools.core.claude.ClaudeMode.IN_APP &&
        f.health != com.lilayam.dellservertools.core.claude.ClaudeHealth.OFFLINE
    asking?.let { speak ->
        StartChatDialog(f.name, hasInApp = chats.isNotEmpty(), rcRunning = rcRunning,
            onSessions = { asking = null; onSessions() },
            onNew = { asking = null; onChat(f.name, speak, ChatTarget.New) },
            onTakeOver = { asking = null; onChat(f.name, speak, ChatTarget.TakeOver()) },
            onLast = { asking = null; onChat(f.name, speak, ChatTarget.Last) },
            onDismiss = { asking = null })
    }
    // No open session to continue: ask, never reopen an archived one by itself.
    return { speak ->
        when {
            !f.trusted && trust != null -> trusting = speak
            rcRunning || chats.isEmpty() -> asking = speak
            else -> onChat(f.name, speak, ChatTarget.Last)
        }
    }
}
