package com.lilayam.dellservertools.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.ServerProfile
import com.lilayam.dellservertools.core.claude.AssistantStatus
import com.lilayam.dellservertools.core.claude.ClaudeStats
import com.lilayam.dellservertools.core.claude.ClaudeStatsFormat
import com.lilayam.dellservertools.core.claude.ClaudeUsage
import com.lilayam.dellservertools.core.claude.ConnectionState
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.ListCard
import com.lilayam.dellservertools.ui.theme.ListRow
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.SectionLabel
import com.lilayam.dellservertools.ui.theme.StatusBadge
import com.lilayam.dellservertools.ui.theme.Tone
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val prettyModels = mapOf(
    "claude-opus-5-5" to "Opus 5.5", "claude-sonnet-5-5" to "Sonnet 5.5",
    "claude-haiku-5-5" to "Haiku 5.5", "claude-fable-5-2" to "Fable 5.2",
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

/** System: the PC's health, Claude use, the tools (Builds, Memory, Search, Connections) and the agent itself. */
@Composable
internal fun SystemPage(
    profile: ServerProfile,
    state: ClaudeHostUiState,
    connections: AssistantStatus?,
    runningBuilds: Int,
    actions: SystemActions,
) {
    val info = state.info
    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, top = 2.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.testTag("claude-system"),
    ) {
        item(key = "deck/top") {}
        state.stats?.let { s ->
            item(key = "deck/health-label") { SectionLabel("PC health") }
            item(key = "deck/health") { HostHealth(s) }
        }
        state.usage?.let { u ->
            item(key = "deck/usage-label") { SectionLabel("Claude use") }
            item(key = "deck/usage") { UsageCard(u) }
        }
        val tools = info != null && (info.hasRuns || info.hasMemory || info.hasSearch || info.hasAssistant)
        if (tools) {
            item(key = "deck/tools") {
                ListCard {
                    var first = true
                    if (info!!.hasRuns) {
                        ToolRow(Icons.Outlined.Build, "Builds", if (runningBuilds > 0) "$runningBuilds running" else "Specs to approve, and builds",
                            first, "open-builds", actions.openBuilds)
                        first = false
                    }
                    if (info.hasMemory) {
                        ToolRow(Icons.Outlined.Description, "Memory", "Long-term notes Claude sessions on this PC can read",
                            first, "open-memory", actions.openMemory, trailing = {
                                TextButton(onClick = actions.remember, modifier = Modifier.heightIn(min = 48.dp).testTag("remember-this")) {
                                    Text("Remember this", color = Deck.cyan, fontSize = BodySp)
                                }
                            })
                        first = false
                    }
                    if (info.hasSearch) {
                        ToolRow(Icons.Outlined.Search, "Search", "Across folders and memory", first, "open-search", actions.openSearch)
                        first = false
                    }
                    if (info.hasAssistant) {
                        val failed = connections?.connections.orEmpty().count { it.state == ConnectionState.FAILED }
                        val total = connections?.connections.orEmpty().size
                        val problem = connections?.error != null || connections?.connectionsError != null
                        ToolRow(Icons.Outlined.Cable, "Connections",
                            when {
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
            item(key = "deck/agent-label") { SectionLabel("Agent") }
            item(key = "deck/agent") { AgentCard(profile, state, actions) }
        }
        item(key = "deck/footer") {
            Text("Tailnet only · owner-locked · paired".uppercase(), color = Deck.dim, fontFamily = Deck.mono, fontSize = 12.sp,
                letterSpacing = 2.sp, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        }
    }
}

@Composable
private fun ToolRow(
    icon: ImageVector,
    title: String,
    sub: String,
    first: Boolean,
    tag: String,
    onClick: () -> Unit,
    bad: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = Deck
    ListRow(first, Modifier.heightIn(min = 64.dp).clickable(onClick = onClick).testTag(tag)) {
        Icon(icon, null, tint = c.dim)
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(sub, color = if (bad) c.downText else c.dim, fontSize = BodySp)
        }
        trailing?.invoke()
        Icon(Icons.Filled.ChevronRight, "Open $title", tint = c.dim)
    }
}

@Composable
private fun HostHealth(stats: ClaudeStats) {
    val h = stats.host
    DeckCard(Modifier.testTag("host-health")) {
        Meter(
            "CPU", h.cpuFraction, "cpu",
            "${ClaudeStatsFormat.percent(h.cpuPercent)} · ${h.cores} cores" +
                (h.load.takeIf { it.size == 3 }?.let { l -> " · load " + l.joinToString(" ") { String.format(Locale.US, "%.2f", it) } } ?: ""),
        )
        Meter(
            "RAM", h.memFraction, "ram",
            "${ClaudeStatsFormat.bytes(h.memUsedBytes)} of ${ClaudeStatsFormat.bytes(h.memTotalBytes)} · " +
                "${ClaudeStatsFormat.bytes(h.memAvailableBytes)} free" +
                (if (h.swapUsedBytes > 0) " · swap ${ClaudeStatsFormat.bytes(h.swapUsedBytes)}" else ""),
        )
        Meter(
            "DISK", h.diskFraction, "disk",
            "${ClaudeStatsFormat.bytes(h.diskUsedBytes)} of ${ClaudeStatsFormat.bytes(h.diskTotalBytes)} · " +
                "${ClaudeStatsFormat.bytes(h.diskFreeBytes)} free · ${h.diskPath}",
        )
        h.uptimeSeconds?.let { up ->
            val since = h.bootTime?.let { t ->
                " · since " + DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault())
                    .format(Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault()))
            } ?: ""
            Text("PC up ${ClaudeStatsFormat.duration(up)}$since", color = Deck.dim, fontFamily = Deck.mono, fontSize = BodySp,
                modifier = Modifier.padding(top = 10.dp).testTag("host-uptime"))
        }
        if (stats.folders.isNotEmpty()) {
            val trees = stats.folders.sumOf { it.worktrees.size }
            Text(
                "Folders ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.sizeBytes })}" +
                    (if (trees > 0) " · worktrees ${ClaudeStatsFormat.bytes(stats.folders.sumOf { it.worktreesBytes })} in $trees" else ""),
                color = if (stats.folders.any { it.needsCleanup }) Deck.waitText else Deck.dim, fontFamily = Deck.mono, fontSize = BodySp,
                modifier = Modifier.padding(top = 4.dp).testTag("host-folders"),
            )
        }
        val running = stats.sessions.size
        val headroom = stats.headroom
        val average = stats.averageSessionMemory
        Text(
            when {
                headroom == null || average == null -> "No sessions running."
                else -> "$running running · room for ~$headroom more at ${ClaudeStatsFormat.bytes(average)} each (by RAM)"
            },
            color = if (headroom != null && headroom < 2) Deck.waitText else Deck.text, fontFamily = Deck.mono, fontSize = BodySp,
            modifier = Modifier.padding(top = 4.dp).testTag("host-headroom"),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentCard(profile: ServerProfile, state: ClaudeHostUiState, actions: SystemActions) {
    val info = state.info ?: return
    DeckCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${profile.host}:${profile.port}", style = com.lilayam.dellservertools.ui.theme.BlueprintText.name, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(end = 10.dp))
            if (!state.needsPairing) StatusBadge("Paired", Tone.OK) else StatusBadge("Not paired", Tone.BAD)
        }
        Text("Agent ${info.agentVersion} · API v${info.apiVersion}", color = Deck.dim, fontSize = BodySp,
            modifier = Modifier.padding(top = 4.dp).testTag("claude-agent-version"))
        state.defaults?.let { d ->
            // Informational: the Claude app sets permission mode, model and effort per session.
            Text("New sessions: model ${prettyModels[d.model] ?: d.model} · effort ${d.effort}", color = Deck.dim, fontFamily = Deck.mono,
                fontSize = BodySp)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
            val update = state.update
            if (update?.available == true) {
                Button(onClick = actions.update, enabled = !state.updating, modifier = Modifier.heightIn(min = 48.dp).testTag("claude-update")) {
                    Text(if (state.updating) "Updating…" else "Update to ${update.latest}")
                }
            } else {
                OutlinedButton(onClick = actions.checkUpdate, enabled = !state.updating,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("claude-check-update")) {
                    Text(if (state.updating) "Restarting…" else "Check for agent update")
                }
            }
        }
        state.updateStatus?.let {
            Text(it, color = Deck.dim, fontFamily = Deck.mono, fontSize = BodySp, modifier = Modifier.padding(top = 8.dp).testTag("claude-update-status"))
        }
    }
}
