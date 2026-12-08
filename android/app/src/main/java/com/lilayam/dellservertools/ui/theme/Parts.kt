package com.lilayam.dellservertools.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The building blocks of the Blueprint soft screens (header, section labels, badges, meters, tiles), so every
// screen draws them the same way. Colours come from [Blueprint.colors]; text from [BlueprintFonts].

/** How a badge or state reads: good, needs a look, failed, or just information. */
enum class Tone { OK, WARN, BAD, NEUTRAL }

/** A screen's top bar: optional back arrow, a small mono line above a bold title, actions, and a thin rule below. */
@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    eyebrow: String? = null,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val c = Blueprint.colors
    // No Surface behind the header, so icons would take the default (black) content colour in dark mode.
    CompositionLocalProvider(LocalContentColor provides c.text) {
    Column(modifier.fillMaxWidth().background(c.background)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(start = if (onBack != null) 4.dp else 20.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            }
            Column(Modifier.weight(1f).padding(start = if (onBack != null) 4.dp else 0.dp)) {
                eyebrow?.let {
                    Text(
                        it.uppercase(),
                        fontFamily = BlueprintFonts.mono,
                        fontSize = 11.sp,
                        letterSpacing = 0.6.sp,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.spokenAs(it),
                    )
                }
                Text(
                    title,
                    fontFamily = BlueprintFonts.sans,
                    fontWeight = FontWeight.Bold,
                    fontSize = 24.sp,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            actions()
        }
        HorizontalDivider(color = c.line)
    }
    }
}

/** A section title: "// TITLE" in mono, the slashes muted. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    val c = Blueprint.colors
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = c.muted)) { append("// ") }
            append(text.uppercase())
        },
        fontFamily = BlueprintFonts.mono,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        letterSpacing = 0.7.sp,
        color = c.accentText,
        modifier = modifier.padding(top = 10.dp, bottom = 2.dp).spokenAs(text),
    )
}

/** A small filled label for a state ("ONLINE", "BUSY"). */
@Composable
fun StatusBadge(text: String, tone: Tone, modifier: Modifier = Modifier) {
    val c = Blueprint.colors
    val (fg, bg) = when (tone) {
        Tone.OK -> c.okText to c.okBg
        Tone.WARN -> c.warnText to c.warnBg
        Tone.BAD -> c.badText to c.badBg
        Tone.NEUTRAL -> c.muted to c.track
    }
    Text(
        text.uppercase(),
        fontFamily = BlueprintFonts.mono,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        letterSpacing = 0.6.sp,
        color = fg,
        maxLines = 1,
        modifier = modifier.background(bg, RoundedCornerShape(2.dp)).padding(horizontal = 8.dp, vertical = 4.dp).spokenAs(text),
    )
}

/** An outlined mono tag for a kind ("VM", "CT", "TEMPLATE"). */
@Composable
fun TagBox(text: String, modifier: Modifier = Modifier) {
    val c = Blueprint.colors
    Text(
        text.uppercase(),
        fontFamily = BlueprintFonts.mono,
        fontSize = 11.sp,
        color = c.text,
        maxLines = 1,
        modifier = modifier.border(1.dp, c.line, RoundedCornerShape(2.dp)).padding(horizontal = 6.dp, vertical = 2.dp).spokenAs(text),
    )
}

/** A usage bar drawn as short segments in a thin box; [fraction] is clamped to 0..1. */
@Composable
fun SegmentedMeter(fraction: Float, modifier: Modifier = Modifier, color: Color = Blueprint.colors.meter) {
    val c = Blueprint.colors
    val f = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
    Box(
        modifier
            .height(10.dp)
            .background(c.track)
            .border(1.dp, c.line)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(f, 0f..1f) },
    ) {
        Canvas(Modifier.fillMaxSize().padding(1.dp)) {
            val seg = 5.dp.toPx()
            val gap = 2.dp.toPx()
            val end = size.width * f
            var x = 0f
            while (x < end) {
                drawRect(color, Offset(x, 0f), Size(minOf(seg, end - x), size.height))
                x += seg + gap
            }
        }
    }
}

/** A row of big mono figures with small labels, split by thin lines ("5 GUESTS | 1 RUNNING"). */
@Composable
fun StatStrip(items: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    val c = Blueprint.colors
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .background(c.card, shape)
            .border(1.dp, c.line, shape),
    ) {
        items.forEachIndexed { i, (value, label) ->
            if (i > 0) VerticalDivider(Modifier.fillMaxHeight(), color = c.line)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp, vertical = 12.dp)) {
                Text(value, fontFamily = BlueprintFonts.mono, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, color = c.text, maxLines = 1)
                Text(label.uppercase(), fontFamily = BlueprintFonts.mono, fontSize = 11.sp, color = c.muted, maxLines = 1)
            }
        }
    }
}

/** A big mono count with its limit beside it ("2 / 5"). */
@Composable
fun BigCount(value: String, of: String?, modifier: Modifier = Modifier) {
    val c = Blueprint.colors
    Text(
        buildAnnotatedString {
            append(value)
            of?.let { withStyle(SpanStyle(fontSize = 20.sp, color = c.muted)) { append(" / $it") } }
        },
        fontFamily = BlueprintFonts.mono,
        fontWeight = FontWeight.SemiBold,
        fontSize = 48.sp,
        lineHeight = 50.sp,
        color = c.text,
        modifier = modifier,
    )
}

/** A square outlined frame for a device or folder icon. */
@Composable
fun IconTile(icon: ImageVector, modifier: Modifier = Modifier) {
    val c = Blueprint.colors
    Box(modifier.size(42.dp).border(1.dp, c.line, RoundedCornerShape(2.dp)), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = c.text)
    }
}

/** A tappable tile with an icon over its label; [primary] fills it with the accent. */
@Composable
fun ActionTile(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false) {
    val c = Blueprint.colors
    val shape = MaterialTheme.shapes.small
    val bg = if (primary) c.accent else c.card
    val fg = if (primary) c.onAccent else c.text
    Column(
        modifier
            .heightIn(min = 84.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, if (primary) c.accent else c.line, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg)
        Text(label, color = fg, fontFamily = BlueprintFonts.sans, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    }
}

/** Joined mono options in one outlined box, one selected; each option is (key, label). */
@Composable
fun SegmentedFilter(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** When set, each option gets the test tag "<tagPrefix>-<key>". */
    tagPrefix: String? = null,
    minHeight: androidx.compose.ui.unit.Dp = 40.dp,
    fontSize: androidx.compose.ui.unit.TextUnit = 13.sp,
) {
    val c = Blueprint.colors
    val shape = MaterialTheme.shapes.small
    Row(
        modifier
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(c.card)
            .border(1.dp, c.line, shape),
    ) {
        options.forEachIndexed { i, (key, label) ->
            if (i > 0) VerticalDivider(Modifier.fillMaxHeight(), color = c.line)
            val on = key == selected
            Box(
                Modifier
                    .heightIn(min = minHeight)
                    .background(if (on) c.text else Color.Transparent)
                    .selectable(selected = on, role = Role.Tab, onClick = { onSelect(key) })
                    .then(if (tagPrefix != null) Modifier.testTag("$tagPrefix-$key") else Modifier)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontFamily = BlueprintFonts.mono,
                    fontWeight = FontWeight.Medium,
                    fontSize = fontSize,
                    color = if (on) c.background else c.text,
                    maxLines = 1,
                )
            }
        }
    }
}

/** A card holding list rows, split by dashed lines; put [ListRow]s inside. */
@Composable
fun ListCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val c = Blueprint.colors
    val shape = MaterialTheme.shapes.medium
    Column(
        modifier
            .fillMaxWidth()
            .background(c.card, shape)
            .border(1.dp, c.line, shape)
            .padding(horizontal = 16.dp, vertical = 2.dp),
    ) { content() }
}

/** One row of a [ListCard]; every row but the first draws a dashed line above itself. */
@Composable
fun ListRow(first: Boolean, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val c = Blueprint.colors
    if (!first) {
        Canvas(Modifier.fillMaxWidth().height(1.dp)) {
            drawLine(
                c.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = size.height,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
            )
        }
    }
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/**
 * Labels are drawn in capitals (and section titles behind "// "), but read out and found by tests as written, so
 * "Storage" stays "Storage" for TalkBack and `onNodeWithText`.
 */
private fun Modifier.spokenAs(text: String): Modifier = clearAndSetSemantics { this.text = AnnotatedString(text) }

/** Text styles shared by the Blueprint screens. */
object BlueprintText {
    val name @Composable get() = MaterialTheme.typography.titleMedium.copy(color = Blueprint.colors.text)
    val meta @Composable get() = MaterialTheme.typography.bodySmall.copy(color = Blueprint.colors.muted, fontSize = 12.5.sp)
}
