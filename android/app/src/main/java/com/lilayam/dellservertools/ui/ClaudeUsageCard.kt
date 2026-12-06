package com.lilayam.dellservertools.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ClaudeUsage
import com.lilayam.dellservertools.core.claude.ClaudeUsageFormat
import com.lilayam.dellservertools.core.claude.UsageGauge
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.Card
import com.lilayam.dellservertools.ui.theme.OutlinedButton
import com.lilayam.dellservertools.ui.theme.SegmentedFilter
import com.lilayam.dellservertools.ui.theme.SegmentedMeter
import com.lilayam.dellservertools.ui.theme.StatusBadge
import com.lilayam.dellservertools.ui.theme.Tone

/**
 * Claude use in the 5-hour and 7-day windows, with who spent it. Always marked an estimate: it is counted from this PC's
 * transcripts, and the bars show how far through each window we are (the plan's limits aren't published).
 */
@Composable
fun UsageCard(usage: ClaudeUsage) {
    val c = Blueprint.colors
    // Saveable: a lazy list drops an item's plain remember state when it scrolls out of view.
    var bySession by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().testTag("usage-card")) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Claude use", color = c.text, fontFamily = BlueprintFonts.mono, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                    modifier = Modifier.weight(1f))
                StatusBadge("Estimate", Tone.NEUTRAL, Modifier.testTag("usage-estimate"))
            }
            ClaudeUsageFormat.gauges(usage).forEach { Gauge(it) }
            Text(ClaudeUsageFormat.caveat(usage), color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
                modifier = Modifier.padding(top = 10.dp).testTag("usage-caveat"))
            val rows = ClaudeUsageFormat.who(usage, bySession)
            if (usage.folders.isNotEmpty() || usage.sessions.isNotEmpty()) {
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Who spent it", color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f))
                    SegmentedFilter(
                        listOf("folder" to "Folders", "session" to "Sessions"), if (bySession) "session" else "folder",
                        { bySession = it == "session" }, Modifier.testTag("usage-who-toggle"),
                    )
                }
                rows.forEachIndexed { i, r ->
                    Column(Modifier.padding(top = 8.dp).semantics(mergeDescendants = true) {}.testTag("usage-who-$i")) {
                        Text(r.label, color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp)
                        SegmentedMeter(r.share, Modifier.fillMaxWidth().padding(top = 3.dp))
                        Text(r.text, color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun Gauge(g: UsageGauge) {
    val c = Blueprint.colors
    val tag = g.title.lowercase()
    Column(Modifier.padding(top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(g.title.uppercase(), color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.width(64.dp))
            SegmentedMeter(g.elapsed, Modifier.weight(1f).testTag("usage-$tag-bar"))
        }
        Text(g.headline, color = c.text, fontFamily = BlueprintFonts.mono, fontSize = 13.sp,
            modifier = Modifier.padding(start = 64.dp, top = 3.dp).testTag("usage-$tag-total"))
        g.parts?.let {
            Text(it, color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
                modifier = Modifier.padding(start = 64.dp).testTag("usage-$tag-parts"))
        }
        Text(g.reset, color = c.muted, fontFamily = BlueprintFonts.mono, fontSize = 11.sp,
            modifier = Modifier.padding(start = 64.dp).testTag("usage-$tag-reset"))
    }
}

/** The Control Deck's memory shortcuts: open the Memory screen, or save a thought right away. */
@Composable
fun MemoryCard(count: Int?, onOpen: () -> Unit, onRemember: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("memory-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Long-term notes Claude sessions on this PC can read." + (count?.let { " $it saved." } ?: ""),
                color = Blueprint.colors.muted, fontFamily = BlueprintFonts.mono, fontSize = 12.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRemember, modifier = Modifier.testTag("remember-this")) { Text("Remember this") }
                OutlinedButton(onClick = onOpen, modifier = Modifier.testTag("open-memory")) { Text("Memory") }
            }
        }
    }
}
