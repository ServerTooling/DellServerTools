package com.lilayam.dellservertools.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.ClaudeHealth
import com.lilayam.dellservertools.core.claude.FolderState
import com.lilayam.dellservertools.core.claude.Pressure
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintColors
import com.lilayam.dellservertools.ui.theme.BlueprintFonts
import com.lilayam.dellservertools.ui.theme.Button
import com.lilayam.dellservertools.ui.theme.SegmentedMeter

/** The Control Deck's colour roles, mapped onto the app theme so every page follows light and dark. */
internal class DeckPalette(c: BlueprintColors) {
    val panel = c.card
    val edge = c.line
    val text = c.text
    val dim = c.muted
    val cyan = c.accentText
    val accent = c.accent
    val onAccent = c.onAccent
    val ok = c.ok
    val okText = c.okText
    val okBg = c.okBg
    val wait = c.warn
    val waitText = c.warnText
    val waitBg = c.warnBg
    val down = c.bad
    val downText = c.badText
    val off = c.off
    val mono = BlueprintFonts.mono
    val sans = BlueprintFonts.sans

    fun of(h: ClaudeHealth) = when (h) {
        ClaudeHealth.ONLINE -> ok
        ClaudeHealth.INPUT_REQUIRED -> wait
        ClaudeHealth.OFFLINE -> down
    }

    fun of(s: FolderState) = when (s) {
        FolderState.NEEDS_YOU -> wait
        FolderState.RUNNING -> ok
        FolderState.IDLE, FolderState.OFFLINE -> off
    }

    fun textOf(s: FolderState) = when (s) {
        FolderState.NEEDS_YOU -> waitText
        FolderState.RUNNING -> okText
        FolderState.IDLE, FolderState.OFFLINE -> dim
    }
}

internal val Deck: DeckPalette
    @Composable @ReadOnlyComposable
    get() = DeckPalette(Blueprint.colors)

/** Content text on every deck page is at least this big. */
internal val BodySp = 14.sp

@Composable
internal fun DeckCard(modifier: Modifier = Modifier, accent: Color = Deck.edge, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier
            .fillMaxWidth()
            .background(Deck.panel, shape)
            .border(BorderStroke(1.dp, accent), shape)
            .padding(16.dp),
    ) { content() }
}

/** A round state dot; [label] is what a screen reader says for it. */
@Composable
internal fun StateDot(color: Color, label: String, modifier: Modifier = Modifier, hollow: Boolean = false) {
    Box(
        modifier
            .size(12.dp)
            .semantics { contentDescription = label }
            .then(if (hollow) Modifier.border(2.dp, color, CircleShape) else Modifier.background(color, CircleShape)),
    )
}

@Composable
internal fun Terminal(text: String, color: Color, tag: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .heightIn(max = 280.dp)
            // The feed stays a dark terminal in both themes, as the text colours are made for it.
            .background(Color(0xFF16171A), RoundedCornerShape(4.dp))
            .border(1.dp, Deck.edge, RoundedCornerShape(4.dp))
            .verticalScroll(rememberScrollState())
            .horizontalScroll(rememberScrollState())
            .padding(12.dp),
    ) {
        Text(text, color = color, fontFamily = Deck.mono, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.testTag(tag))
    }
}

/** A deck button: 48 dp tall at least, [primary] filled with the accent, else outlined. */
@Composable
internal fun DeckButton(
    label: String,
    tag: String,
    busy: Boolean,
    primary: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(6.dp)
    if (primary) {
        Button(
            onClick = onClick, enabled = !busy, shape = shape, contentPadding = PaddingValues(horizontal = 8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Deck.accent, contentColor = Deck.onAccent),
            modifier = modifier.heightIn(min = 48.dp).testTag(tag),
        ) { Text(label, fontFamily = Deck.sans, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1) }
    } else {
        TextButton(
            onClick = onClick, enabled = !busy, shape = shape, contentPadding = PaddingValues(horizontal = 8.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = Deck.text),
            modifier = modifier.heightIn(min = 48.dp).border(1.dp, Deck.edge, shape).testTag(tag),
        ) { Text(label, fontFamily = Deck.sans, fontWeight = FontWeight.Medium, fontSize = 15.sp, maxLines = 1) }
    }
}

@Composable
internal fun Meter(label: String, fraction: Float, tag: String, detail: String) {
    val color = when (Pressure.of(fraction)) {
        Pressure.OK -> Blueprint.colors.meter
        Pressure.HIGH -> Deck.wait
        Pressure.CRITICAL -> Deck.down
    }
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Deck.text, fontFamily = Deck.mono, fontSize = BodySp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.width(56.dp))
            SegmentedMeter(fraction, Modifier.weight(1f).testTag("meter-$tag"), color = color)
        }
        Text(detail, color = Deck.dim, fontFamily = Deck.mono, fontSize = BodySp,
            modifier = Modifier.padding(top = 3.dp).testTag("meter-$tag-detail"))
    }
}

