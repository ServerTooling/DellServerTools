package com.lilayam.dellservertools.desktop.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ChatHelper
import com.lilayam.dellservertools.core.claude.ChatHelpers
import com.lilayam.dellservertools.core.claude.HelperKind
import com.lilayam.dellservertools.core.claude.HelperLine
import com.lilayam.dellservertools.core.claude.HelperLogState
import com.lilayam.dellservertools.core.claude.HelperState

/** "AGENT · 4m 10s · 12 tools": what a helper is and how far it got. */
internal fun helperFacts(h: ChatHelper, now: Double): String = listOfNotNull(
    when (h.kind) { HelperKind.AGENT -> "AGENT"; HelperKind.COMMAND -> "COMMAND"; HelperKind.TASK -> "TASK" },
    ChatHelpers.elapsed(h.seconds(now)),
    h.tools.takeIf { it > 0 }?.let { if (it == 1) "1 tool" else "$it tools" },
).joinToString(" · ")

/**
 * The helpers of this chat beside it, in the room a wide window leaves next to the messages: always in sight while
 * they work, running ones first. Shown once the chat has had a helper; a click opens one's log.
 */
@Composable
internal fun HelpersRail(helpers: List<ChatHelper>, now: Double, onOpen: (String) -> Unit) {
    val (running, done) = helpers.partition { it.running }
    Column(
        Modifier.width(300.dp).fillMaxHeight().border(1.dp, MaterialTheme.colorScheme.outlineVariant)
            .padding(12.dp).testTag("helpers-rail"),
    ) {
        Text("Helpers", fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text(ChatHelpers.strip(helpers, now) ?: "None running", fontFamily = FontFamily.Monospace, fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp, bottom = 8.dp).testTag("helpers-summary"))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (running.isNotEmpty()) item(key = "h-running") { Label("// RUNNING · ${running.size}") }
            items(running, key = { it.id }) { HelperCard(it, now) { onOpen(it.id) } }
            if (done.isNotEmpty()) item(key = "h-done") { Label("// FINISHED · ${done.size}") }
            items(done, key = { it.id }) { HelperCard(it, now) { onOpen(it.id) } }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun HelperCard(h: ChatHelper, now: Double, onOpen: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp))
            .clickable(onClick = onOpen).padding(10.dp).testTag("helper-${h.id}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StateDot(h.state)
            Text(h.description, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp))
        }
        Text(helperFacts(h, now), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        Text(h.detail, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = if (h.state == HelperState.FAILED) DeckColors.bad else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun StateDot(state: HelperState) {
    if (state == HelperState.RUNNING) {
        // A faint ring under the spinner, so a running helper reads as one even in a still frame.
        Box(Modifier.size(12.dp).border(1.5.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)) {
            CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
        }
    } else {
        val color = when (state) {
            HelperState.COMPLETED -> DeckColors.ok
            HelperState.FAILED -> DeckColors.bad
            else -> DeckColors.off
        }
        Box(Modifier.size(10.dp).background(color, CircleShape))
    }
}

/** One helper's log: what it ran and wrote, followed while it runs. */
@Composable
internal fun HelperLogDialog(log: HelperLogState, now: Double, onDismiss: () -> Unit) {
    val h = log.helper
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.width(640.dp).testTag("helper-log"),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (h != null) StateDot(h.state)
                Text(h?.description ?: "Helper", maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp))
            }
        },
        text = {
            Column {
                if (h != null) {
                    Text(helperFacts(h, now) + " · " + (if (h.running) "following live" else h.state.label.lowercase()),
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.testTag("helper-log-facts"))
                    if (!h.running && h.summary.isNotEmpty()) {
                        Text(h.summary, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp).fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(3.dp)).padding(10.dp)
                            .testTag("helper-log-summary"))
                    }
                }
                log.error?.let { Text(it, color = DeckColors.warn, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp).testTag("helper-log-error")) }
                when {
                    log.loading -> CircularProgressIndicator(Modifier.padding(16.dp).size(22.dp), strokeWidth = 2.dp)
                    log.lines.isEmpty() -> Text(
                        if (h?.kind == HelperKind.AGENT) "Nothing in its log yet." else "This helper keeps no log the app can show.",
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp).testTag("helper-log-empty"))
                    else -> SelectionContainer {
                        LazyColumn(Modifier.heightIn(max = 460.dp).padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(log.lines, key = { it.n }) { LogLine(it) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("helper-log-close")) { Text("Done") } },
    )
}

@Composable
private fun LogLine(line: HelperLine) {
    when (line.kind) {
        HelperLine.Kind.TOOL -> Text("› " + line.text, fontFamily = FontFamily.Monospace, fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("helper-line-tool"))
        HelperLine.Kind.ERROR -> Text("✕ " + line.text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = DeckColors.bad,
            modifier = Modifier.testTag("helper-line-error"))
        HelperLine.Kind.TEXT -> Text(line.text, fontSize = 13.sp, modifier = Modifier.testTag("helper-line-text"))
    }
}
