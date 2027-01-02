package com.lilayam.dellservertools.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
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
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import kotlinx.coroutines.delay

/**
 * Now in Unix seconds, moving every [ChatHelpers.TICK_SECONDS] while [ticking]: a helper's clock on screen is live
 * but doesn't flicker every second. Tests move it with [helperClockForTests].
 */
@Composable
internal fun helperClock(ticking: Boolean): Double {
    val now by produceState(clockNow(), ticking) {
        while (ticking) {
            delay(ChatHelpers.TICK_SECONDS * 1000)
            value = clockNow()
        }
    }
    return now
}

/** A fixed "now" for screenshots and tests; null in the app. */
@Volatile
internal var helperClockForTests: (() -> Double)? = null

private fun clockNow() = helperClockForTests?.invoke() ?: (System.currentTimeMillis() / 1000.0)

/**
 * The one line above the message box while helpers run: how many, the one running longest and for how long. Gone
 * when none runs; a tap opens the helpers sheet.
 */
@Composable
internal fun HelperStrip(helpers: List<ChatHelper>, onOpen: () -> Unit) {
    val c = Blueprint.colors
    val running = helpers.any { it.running }
    val now = helperClock(running)
    val text = ChatHelpers.strip(helpers, now) ?: return
    Row(
        Modifier
            .fillMaxWidth()
            .background(c.card)
            .border(1.dp, c.line)
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("helpers-strip"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.accentText)
        Text(text, color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 10.dp))
        Text("›", color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 14.sp)
    }
}

/** Every helper of this chat: running ones first, then the finished ones. A tap on one opens its log. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HelpersSheet(helpers: List<ChatHelper>, onOpenLog: (String) -> Unit, onDismiss: () -> Unit) {
    val c = Blueprint.colors
    val now = helperClock(helpers.any { it.running })
    val (running, done) = helpers.partition { it.running }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.background, modifier = Modifier.testTag("helpers-sheet")) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Helpers", color = c.text, fontFamily = BlueprintFonts.sans, fontWeight = FontWeight.Bold, fontSize = 20.sp,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("helpers-close")) { Text("Done") }
            }
            Text("Work Claude handed to helpers in this chat. Tap one to see what it did.", color = c.muted,
                fontSize = 13.sp, modifier = Modifier.padding(bottom = 10.dp))
            if (helpers.isEmpty()) {
                Text("No helpers yet.", color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 12.dp).testTag("helpers-empty"))
            }
            LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (running.isNotEmpty()) item(key = "h-running") { SectionLabel("// RUNNING · ${running.size}") }
                items(running, key = { it.id }) { HelperCard(it, now) { onOpenLog(it.id) } }
                if (done.isNotEmpty()) item(key = "h-done") { SectionLabel("// FINISHED · ${done.size}") }
                items(done, key = { it.id }) { HelperCard(it, now) { onOpenLog(it.id) } }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, color = Blueprint.colors.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
}

/** "AGENT · 4m 10s · 12 tools": what a helper is and how far it got. */
internal fun helperFacts(h: ChatHelper, now: Double): String = listOfNotNull(
    when (h.kind) { HelperKind.AGENT -> "AGENT"; HelperKind.COMMAND -> "COMMAND"; HelperKind.TASK -> "TASK" },
    ChatHelpers.elapsed(h.seconds(now)),
    h.tools.takeIf { it > 0 }?.let { if (it == 1) "1 tool" else "$it tools" },
).joinToString(" · ")

@Composable
private fun HelperCard(h: ChatHelper, now: Double, onOpen: () -> Unit) {
    val c = Blueprint.colors
    Column(
        Modifier
            .fillMaxWidth()
            .border(1.dp, c.line, RoundedCornerShape(4.dp))
            .background(c.card, RoundedCornerShape(4.dp))
            .clickable(onClick = onOpen)
            .padding(12.dp)
            .testTag("helper-${h.id}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StateDot(h.state)
            Text(h.description, color = c.text, fontWeight = FontWeight.SemiBold, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 8.dp))
        }
        Text(helperFacts(h, now), color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
            modifier = Modifier.padding(top = 4.dp))
        Text(h.detail, color = if (h.state == HelperState.FAILED) c.badText else c.text, fontFamily = BlueprintFonts.mono,
            fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun StateDot(state: HelperState) {
    val c = Blueprint.colors
    if (state == HelperState.RUNNING) {
        // A faint ring under the spinner, so a running helper reads as one even in a still frame.
        Box(Modifier.size(12.dp).border(1.5.dp, c.line, CircleShape)) {
            CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.accentText)
        }
    } else {
        val color = when (state) {
            HelperState.COMPLETED -> c.ok
            HelperState.FAILED -> c.badText
            else -> c.muted
        }
        Box(Modifier.size(10.dp).background(color, CircleShape))
    }
}

/** One helper's log: what it ran and wrote, following along while it runs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HelperLogSheet(log: HelperLogState, onDismiss: () -> Unit) {
    val c = Blueprint.colors
    val h = log.helper
    val now = helperClock(h?.running == true)
    val list = rememberLazyListState()
    LaunchedEffect(log.lines.size) { if (log.lines.isNotEmpty()) list.animateScrollToItem(log.lines.lastIndex) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = c.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("helper-log")) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (h != null) StateDot(h.state)
                Text(h?.description ?: "Helper", color = c.text, fontFamily = BlueprintFonts.sans, fontWeight = FontWeight.Bold,
                    fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 8.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("helper-log-close")) { Text("Done") }
            }
            if (h != null) {
                Text(helperFacts(h, now) + " · " + (if (h.running) "following live" else h.state.label.lowercase()),
                    color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp, modifier = Modifier.testTag("helper-log-facts"))
                if (!h.running && h.summary.isNotEmpty()) {
                    Text(h.summary, color = c.text, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp).fillMaxWidth().border(1.dp, c.line, RoundedCornerShape(3.dp))
                            .padding(10.dp).testTag("helper-log-summary"))
                }
            }
            log.error?.let { Text(it, color = c.warnText, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp).testTag("helper-log-error")) }
            when {
                log.loading -> CircularProgressIndicator(Modifier.padding(16.dp).size(22.dp), color = c.muted, strokeWidth = 2.dp)
                log.lines.isEmpty() -> Text(
                    if (h?.kind == HelperKind.AGENT) "Nothing in its log yet." else "This helper keeps no log the app can show.",
                    color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 12.dp).testTag("helper-log-empty"))
                else -> LazyColumn(state = list, modifier = Modifier.heightIn(max = 520.dp).padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(log.lines, key = { it.n }) { LogLine(it) }
                }
            }
        }
    }
}

@Composable
private fun LogLine(line: HelperLine) {
    val c = Blueprint.colors
    when (line.kind) {
        HelperLine.Kind.TOOL -> Text("› " + line.text, color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
            maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("helper-line-tool"))
        HelperLine.Kind.ERROR -> Text("✕ " + line.text, color = c.badText, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
            maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("helper-line-error"))
        HelperLine.Kind.TEXT -> Text(line.text, color = c.text, fontSize = 13.sp, modifier = Modifier.testTag("helper-line-text"))
    }
}
