package com.lilayam.dellservertools.desktop.claude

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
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
import com.lilayam.dellservertools.desktop.ExternalLinks

/**
 * Claude's reply text, its Markdown shown formatted (parsing lives in core). The chat's message container makes it
 * selectable (a second SelectionContainer inside it breaks mouse selection).
 */
@Composable
internal fun ReplyMarkdown(text: String) {
    val blocks = remember(text) { Markdown.parse(text) }
    Blocks(blocks)
}

@Composable
private fun Blocks(blocks: List<MdBlock>, depth: Int = 0) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { blocks.forEach { Block(it, depth) } }
}

private val track: Color @Composable get() = MaterialTheme.colorScheme.surfaceVariant
private val line: Color @Composable get() = MaterialTheme.colorScheme.outlineVariant

@Composable
private fun Block(b: MdBlock, depth: Int) {
    when (b) {
        is MdBlock.Paragraph -> Text(styled(b.spans), modifier = Modifier.testTag("md-paragraph"))
        is MdBlock.Heading -> Text(
            styled(b.spans), fontWeight = FontWeight.Bold,
            fontSize = when (b.level) { 1 -> 20.sp; 2 -> 18.sp; 3 -> 16.sp; else -> 15.sp },
            modifier = Modifier.padding(top = 4.dp).testTag("md-heading"),
        )
        is MdBlock.ListBlock -> Column(Modifier.testTag("md-list"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            b.items.forEachIndexed { n, item ->
                Row {
                    Text(if (b.ordered) "${b.start + n}." else BULLETS[depth % BULLETS.size],
                        modifier = Modifier.widthIn(min = if (b.ordered) 24.dp else 16.dp).padding(end = 4.dp))
                    Box(Modifier.weight(1f)) { Blocks(item, depth + 1) }
                }
            }
        }
        is MdBlock.Code -> Text(
            b.code, fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = false,
            modifier = Modifier.fillMaxWidth().background(track, RoundedCornerShape(3.dp))
                .horizontalScroll(rememberScrollState()).padding(10.dp).testTag("md-code"),
        )
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min).testTag("md-quote")) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(line))
            Box(Modifier.padding(start = 10.dp)) { Blocks(b.blocks, depth) }
        }
        MdBlock.Rule -> Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(1.dp).background(line).testTag("md-rule"))
        is MdBlock.Table -> Row(Modifier.horizontalScroll(rememberScrollState()).border(1.dp, line, RoundedCornerShape(3.dp)).testTag("md-table")) {
            b.header.forEachIndexed { col, head ->
                val align = when (b.align.getOrNull(col)) {
                    MdAlign.CENTER -> Alignment.CenterHorizontally
                    MdAlign.END -> Alignment.End
                    else -> Alignment.Start
                }
                Column(horizontalAlignment = align) {
                    Cell(head, header = true)
                    b.rows.forEach { row -> Cell(row[col], header = false) }
                }
            }
        }
    }
}

@Composable
private fun Cell(spans: List<MdSpan>, header: Boolean) {
    Text(styled(spans), fontSize = 14.sp, softWrap = false, fontWeight = if (header) FontWeight.Bold else null,
        modifier = Modifier.background(if (header) track else Color.Transparent).padding(horizontal = 10.dp, vertical = 5.dp))
}

private val BULLETS = listOf("•", "◦", "▪")

@Composable
private fun styled(spans: List<MdSpan>): AnnotatedString {
    val link = MaterialTheme.colorScheme.primary
    val code = track
    return remember(spans, link, code) { annotate(spans, link, code) }
}

private fun annotate(spans: List<MdSpan>, linkColor: Color, codeBg: Color): AnnotatedString = buildAnnotatedString {
    val linkStyle = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
    for (s in spans) {
        val style = SpanStyle(
            fontWeight = if (s.bold) FontWeight.Bold else null,
            fontStyle = if (s.italic) FontStyle.Italic else null,
            fontFamily = if (s.code) FontFamily.Monospace else null,
            fontSize = if (s.code) 0.9.em else TextUnit.Unspecified,
            background = if (s.code) codeBg else Color.Unspecified,
            textDecoration = if (s.strike) TextDecoration.LineThrough else null,
        )
        val url = s.url
        // Only http(s) links open, in the default browser; anything else (file:, javascript:, ...) stays plain text.
        if (url == null || !ExternalLinks.isSafe(url)) withStyle(style) { append(s.text) }
        else withLink(LinkAnnotation.Clickable(url, linkStyle) { ExternalLinks.open(url) }) { withStyle(style) { append(s.text) } }
    }
}
