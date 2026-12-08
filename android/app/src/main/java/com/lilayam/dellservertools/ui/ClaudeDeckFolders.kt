package com.lilayam.dellservertools.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.DeckFolders
import com.lilayam.dellservertools.core.claude.DeckNavState
import com.lilayam.dellservertools.core.claude.DeckNavigator
import com.lilayam.dellservertools.core.claude.FoldersTab
import com.lilayam.dellservertools.core.claude.FolderRow
import com.lilayam.dellservertools.core.claude.FolderSplit
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.SectionLabel
import com.lilayam.dellservertools.ui.theme.SegmentedFilter

internal class FoldersActions(
    val open: (String) -> Unit,
    val show: (String) -> Unit,
    val hide: (String) -> Unit,
    val pin: (String) -> Unit,
    val unpin: (String) -> Unit,
    val newFolder: () -> Unit,
)

/**
 * Folders: My folders and Hidden, each with its own search. Everything is reachable by scrolling (a lazy list, so a
 * hundred folders cost nothing) as well as by search. Without folder preferences (an older agent) it is one list of
 * every folder, with no Hide, Show or pin.
 */
@Composable
internal fun FoldersPage(
    split: FolderSplit, editable: Boolean, nowSeconds: Long, nav: DeckNavState, navigator: DeckNavigator, actions: FoldersActions,
    loading: Boolean = false,
) {
    val hidden = editable && nav.tab == FoldersTab.HIDDEN
    val query = if (hidden) nav.hiddenQuery else nav.mineQuery
    val list = DeckFolders.search(if (hidden) split.hidden else split.mine, query)
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (editable) {
            SegmentedFilter(
                listOf("mine" to "My folders ${split.mine.size}", "hidden" to "Hidden ${split.hidden.size}"), if (hidden) "hidden" else "mine", { navigator.tab(if (it == "hidden") FoldersTab.HIDDEN else FoldersTab.MINE) },
                Modifier.fillMaxWidth().padding(top = 8.dp).testTag("folders-tabs"),
                tagPrefix = "folders-tab", minHeight = 48.dp, fontSize = 14.sp,
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { navigator.query(if (hidden) FoldersTab.HIDDEN else FoldersTab.MINE, it) },
                placeholder = { Text(if (hidden) "Search ${split.hidden.size} hidden folders" else if (editable) "Search my folders" else "Search folders") },
                leadingIcon = { Icon(Icons.Filled.Search, null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                textStyle = TextStyle(fontSize = 16.sp),
                modifier = Modifier.weight(1f).testTag("folders-search"),
            )
            if (!hidden) {
                IconButton(onClick = actions.newFolder, modifier = Modifier.size(48.dp).border(1.dp, Deck.edge, RoundedCornerShape(6.dp)).testTag("claude-new-node")) {
                    Icon(Icons.Filled.Add, "New or cloned folder", tint = Deck.text)
                }
            }
        }
        LazyColumn(
            contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f).testTag("claude-folders"),
        ) {
            if (list.isEmpty()) {
                item(key = "deck/empty") {
                    Text(
                        when {
                            loading -> "Loading your folders…"
                            query.isNotBlank() -> "No folder matches “${query.trim()}”."
                            hidden -> "No hidden folders. Hide a folder from its menu and it moves here."
                            split.hidden.isNotEmpty() -> "No folders in My folders. Show some from Hidden, or add one with +."
                            else -> "No folders in ~/repos yet. Clone one with +."
                        },
                        color = Deck.dim, fontSize = BodySp, modifier = Modifier.padding(top = 8.dp).testTag(if (loading) "folders-loading" else "folders-empty"),
                    )
                }
            }
            items(list, key = { it.name }) { r ->
                if (hidden) HiddenRow(r, nowSeconds, actions) else MineRow(r, editable, nowSeconds, actions)
            }
            if (!hidden && list.isNotEmpty() && editable) {
                item(key = "deck/hint") {
                    Text("Recently used first. Hide a folder from its menu and it moves to Hidden.", color = Deck.dim, fontSize = BodySp,
                        modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun MineRow(r: FolderRow, editable: Boolean, nowSeconds: Long, actions: FoldersActions) {
    val c = Deck
    val shape = RoundedCornerShape(8.dp)
    var menu by remember { mutableStateOf(false) }
    val meta = listOfNotNull(
        r.state.label, DeckFolders.sessionsText(r.sessions), DeckFolders.ago(r.lastUsed, nowSeconds),
    )
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).border(1.dp, if (r.state.name == "NEEDS_YOU") c.wait else c.edge, shape)
            .background(c.panel, shape).clickable { actions.open(r.name) }.padding(start = 16.dp).testTag("folder-${r.name}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StateDot(c.of(r.state), r.state.label, hollow = r.state.name == "OFFLINE" || r.state.name == "IDLE")
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(r.name, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(meta.joinToString(" · "), color = if (r.state.name == "NEEDS_YOU") c.waitText else c.dim, fontSize = BodySp,
                modifier = Modifier.testTag("folder-meta-${r.name}"))
        }
        if (r.pinned) Icon(Icons.Filled.PushPin, "Pinned", tint = c.cyan, modifier = Modifier.size(20.dp).testTag("pinned-${r.name}"))
        if (editable) {
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("folder-menu-${r.name}")) {
                    Icon(Icons.Filled.MoreVert, "Menu for ${r.name}", tint = c.dim)
                }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (r.pinned) "Unpin folder" else "Pin folder", fontSize = 16.sp) },
                        onClick = { menu = false; if (r.pinned) actions.unpin(r.name) else actions.pin(r.name) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag(if (r.pinned) "unpin-${r.name}" else "pin-${r.name}"),
                    )
                    DropdownMenuItem(
                        text = { Text("Hide folder", fontSize = 16.sp) },
                        onClick = { menu = false; actions.hide(r.name) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("hide-${r.name}"),
                    )
                }
            }
        } else {
            Box(Modifier.width(8.dp))
        }
    }
}

@Composable
private fun HiddenRow(r: FolderRow, nowSeconds: Long, actions: FoldersActions) {
    val c = Deck
    val shape = RoundedCornerShape(8.dp)
    val used = DeckFolders.ago(r.lastUsed, nowSeconds)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).border(1.dp, c.edge, shape).background(c.panel, shape)
            .clickable { actions.open(r.name) }.padding(start = 16.dp, end = 8.dp).testTag("folder-${r.name}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(r.name, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (used == null) "Not used yet" else "Last used $used", color = c.dim, fontSize = BodySp)
        }
        OutlinedButton(onClick = { actions.show(r.name) }, modifier = Modifier.heightIn(min = 48.dp).testTag("show-${r.name}")) { Text("Show") }
    }
}
