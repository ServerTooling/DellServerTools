package com.lilayam.dellservertools.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.lilayam.dellservertools.core.claude.Markdown
import com.lilayam.dellservertools.core.claude.MdAlign
import com.lilayam.dellservertools.core.claude.MdBlock
import com.lilayam.dellservertools.core.claude.MdSpan
import com.lilayam.dellservertools.ui.theme.Blueprint
import com.lilayam.dellservertools.ui.theme.BlueprintColors
import com.lilayam.dellservertools.ui.theme.BlueprintFonts

/** Claude's reply text, its Markdown ([Markdown]) shown formatted. Parsing lives in core; this only draws it. */
@Composable
internal fun ReplyMarkdown(text: String) {
    val blocks = remember(text) { Markdown.parse(text) }
    Blocks(blocks)
}

@Composable
private fun Blocks(blocks: List<MdBlock>, depth: Int = 0) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { Block(it, depth) }
    }
}

@Composable
private fun Block(b: MdBlock, depth: Int) {
    val c = Blueprint.colors
    when (b) {
        is MdBlock.Paragraph -> Text(styled(b.spans), color = c.text, modifier = Modifier.testTag("md-paragraph"))
        is MdBlock.Heading -> Text(
            styled(b.spans), color = c.text, fontFamily = BlueprintFonts.sans, fontWeight = FontWeight.Bold,
            fontSize = when (b.level) { 1 -> 20.sp; 2 -> 18.sp; 3 -> 16.sp; else -> 15.sp },
            modifier = Modifier.padding(top = 4.dp).testTag("md-heading"),
        )
        is MdBlock.ListBlock -> Column(Modifier.testTag("md-list"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            b.items.forEachIndexed { n, item ->
                Row {
                    Text(
                        if (b.ordered) "${b.start + n}." else BULLETS[depth % BULLETS.size],
                        color = c.muted, fontFamily = if (b.ordered) BlueprintFonts.mono else null,
                        modifier = Modifier.widthIn(min = if (b.ordered) 24.dp else 16.dp).padding(end = 4.dp),
                    )
                    Box(Modifier.weight(1f)) { Blocks(item, depth + 1) }
                }
            }
        }
        is MdBlock.Code -> Text(
            b.code, fontFamily = BlueprintFonts.mono, fontSize = 12.sp, color = c.text, softWrap = false,
            modifier = Modifier.fillMaxWidth().background(c.track, RoundedCornerShape(3.dp))
                .horizontalScroll(rememberScrollState()).padding(10.dp).testTag("md-code"),
        )
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min).testTag("md-quote")) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(c.line))
            Box(Modifier.padding(start = 10.dp)) { Blocks(b.blocks, depth) }
        }
        MdBlock.Rule -> Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(c.line).testTag("md-rule"))
        is MdBlock.Table -> Table(b, c)
    }
}

/**
 * A table drawn column by column, each cell on one line: every row is then the same height across columns, so the
 * grid lines up without a custom layout, and a wide table scrolls sideways instead of squeezing.
 */
@Composable
private fun Table(t: MdBlock.Table, c: BlueprintColors) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()).border(1.dp, c.line, RoundedCornerShape(3.dp)).testTag("md-table"),
    ) {
        t.header.forEachIndexed { col, head ->
            val align = when (t.align.getOrNull(col)) {
                MdAlign.CENTER -> Alignment.CenterHorizontally
                MdAlign.END -> Alignment.End
                else -> Alignment.Start
            }
            Column(horizontalAlignment = align) {
                Cell(head, c, header = true)
                t.rows.forEach { row -> Cell(row[col], c, header = false) }
            }
        }
    }
}

@Composable
private fun Cell(spans: List<MdSpan>, c: BlueprintColors, header: Boolean) {
    Text(
        styled(spans), color = c.text, fontSize = 14.sp, softWrap = false,
        fontWeight = if (header) FontWeight.Bold else null,
        modifier = Modifier.background(if (header) c.track else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

private val BULLETS = listOf("•", "◦", "▪")

@Composable
private fun styled(spans: List<MdSpan>): AnnotatedString {
    val c = Blueprint.colors
    val uri = LocalUriHandler.current
    return remember(spans, c) { annotate(spans, c, uri) }
}

private fun annotate(spans: List<MdSpan>, c: BlueprintColors, uri: UriHandler): AnnotatedString = buildAnnotatedString {
    val linkStyle = TextLinkStyles(SpanStyle(color = c.accentText, textDecoration = TextDecoration.Underline))
    for (s in spans) {
        val style = SpanStyle(
            fontWeight = if (s.bold) FontWeight.Bold else null,
            fontStyle = if (s.italic) FontStyle.Italic else null,
            fontFamily = if (s.code) BlueprintFonts.mono else null,
            fontSize = if (s.code) 0.9.em else TextUnit.Unspecified,
            background = if (s.code) c.track else Color.Unspecified,
            textDecoration = if (s.strike) TextDecoration.LineThrough else null,
        )
        val url = s.url
        if (url == null) withStyle(style) { append(s.text) }
        // A phone without a browser mustn't crash the chat on a tap.
        else withLink(LinkAnnotation.Url(url, linkStyle) { runCatching { uri.openUri(url) } }) {
            withStyle(style) { append(s.text) }
        }
    }
}
