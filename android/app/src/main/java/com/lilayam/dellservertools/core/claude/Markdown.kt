package com.lilayam.dellservertools.core.claude

/**
 * The GitHub-flavoured Markdown Claude writes in its replies, parsed into blocks of styled text so the chat can show
 * it formatted instead of as raw `**`, `|---|` and backticks.
 *
 * Deliberately small: the blocks and inline styles Claude actually uses, not all of CommonMark. The one hard rule is
 * that no text is ever lost: markup that isn't recognised or isn't closed (a reply still streaming in) stays in the
 * text as typed.
 */
object Markdown {
    fun parse(text: String): List<MdBlock> = Blocks(text.replace("\r\n", "\n").replace('\t', ' ').lines()).parse()

    /** Inline markup of one line or paragraph as styled runs (adjacent runs of the same style merged). */
    fun inline(text: String): List<MdSpan> = merge(Inline(text).parse(MdSpan("")))

    private fun merge(spans: List<MdSpan>): List<MdSpan> {
        val out = ArrayList<MdSpan>()
        for (s in spans) {
            if (s.text.isEmpty()) continue
            val last = out.lastOrNull()
            if (last != null && last.copy(text = "") == s.copy(text = "")) out[out.size - 1] = last.copy(text = last.text + s.text)
            else out += s
        }
        return out
    }

    private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})\\s*([^`\\s]*).*$")
    private val HEADING = Regex("^ {0,3}(#{1,6})(?:\\s+(.*?))?(?:\\s+#+)?\\s*$")
    private val RULE = Regex("^ {0,3}([-*_])(?: *\\1){2,} *$")
    private val QUOTE = Regex("^ {0,3}> ?(.*)$")
    private val ITEM = Regex("^( *)([-*+]|\\d{1,9}[.)])( +|$)(.*)$")
    private val ALIGN_CELL = Regex("^\\s*:?-+:?\\s*$")

    private fun indent(line: String) = line.length - line.trimStart(' ').length

    private fun isTableStart(lines: List<String>, i: Int): Boolean {
        if (i + 1 >= lines.size || '|' !in lines[i]) return false
        val align = lines[i + 1]
        if ('|' !in align && '|' !in lines[i].trim().removePrefix("|").removeSuffix("|")) return false
        val cells = splitRow(align)
        return cells.isNotEmpty() && cells.all { ALIGN_CELL.matches(it) } && cells.size == splitRow(lines[i]).size
    }

    /** A table row's cells: outer pipes dropped, split on pipes that aren't escaped or inside a code span. */
    private fun splitRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length - 1)
        val cells = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '\\' && i + 1 < s.length && s[i + 1] == '|' -> { cur.append('|'); i += 2; continue }
                ch == '`' -> {
                    val n = runLength(s, i, '`')
                    val close = findBackticks(s, s.length, i + n, n)
                    if (close >= 0) {
                        // As on GitHub, \| is a pipe even in a cell's code (the only way to write one there).
                        cur.append(s.substring(i, close + n).replace("\\|", "|")); i = close + n; continue
                    }
                    cur.append(s, i, i + n); i += n; continue
                }
                ch == '|' -> { cells += cur.toString().trim(); cur.clear() }
                else -> cur.append(ch)
            }
            i++
        }
        cells += cur.toString().trim()
        return cells
    }

    private fun alignOf(cell: String): MdAlign {
        val c = cell.trim()
        return when {
            c.startsWith(":") && c.endsWith(":") -> MdAlign.CENTER
            c.endsWith(":") -> MdAlign.END
            else -> MdAlign.START
        }
    }

    private class Blocks(val lines: List<String>) {
        var i = 0

        fun parse(): List<MdBlock> {
            val out = ArrayList<MdBlock>()
            while (i < lines.size) {
                val line = lines[i]
                if (line.isBlank()) { i++; continue }
                out += block(line)
            }
            return out
        }

        /**
         * Whether [line] starts a block of its own rather than continuing the text above. Inside a paragraph
         * ([inParagraph]) only a list starting at 1 does, as on GitHub, so "2024. was a year" stays text.
         */
        private fun startsBlock(line: String, at: Int, inParagraph: Boolean = false): Boolean =
            FENCE.matches(line) || HEADING.matches(line) || RULE.matches(line) || QUOTE.matches(line) ||
                ITEM.matchEntire(line)?.let {
                    it.groupValues[4].isNotBlank() &&
                        (!inParagraph || !it.groupValues[2].first().isDigit() || it.groupValues[2].dropLast(1) == "1")
                } == true || isTableStart(lines, at)

        private fun block(line: String): MdBlock {
            FENCE.matchEntire(line)?.let { return code(it) }
            if (isTableStart(lines, i)) return table()
            HEADING.matchEntire(line)?.let {
                i++
                return MdBlock.Heading(it.groupValues[1].length, inline(it.groupValues[2]))
            }
            if (RULE.matches(line)) { i++; return MdBlock.Rule }
            if (QUOTE.matches(line)) return quote()
            ITEM.matchEntire(line)?.let { return list(it.groupValues[2].first().isDigit()) }
            return paragraph()
        }

        private fun code(m: MatchResult): MdBlock {
            val fence = m.groupValues[1]
            val opening = lines[i]
            val strip = indent(opening)
            i++
            val body = ArrayList<String>()
            while (i < lines.size) {
                val l = lines[i]
                val t = l.trim()
                i++
                if (t.length >= fence.length && t.all { it == fence[0] }) break
                body += l.drop(minOf(strip, indent(l)))
            }
            return MdBlock.Code(m.groupValues[2], body.joinToString("\n"))
        }

        private fun table(): MdBlock {
            val header = splitRow(lines[i]).map { inline(it) }
            val align = splitRow(lines[i + 1]).map { alignOf(it) }
            i += 2
            val rows = ArrayList<List<List<MdSpan>>>()
            while (i < lines.size && lines[i].isNotBlank() && '|' in lines[i]) {
                val cells = splitRow(lines[i])
                rows += List(header.size) { c -> inline(cells.getOrElse(c) { "" }) }
                i++
            }
            return MdBlock.Table(header, align, rows)
        }

        private fun quote(): MdBlock {
            val body = ArrayList<String>()
            while (i < lines.size) {
                val m = QUOTE.matchEntire(lines[i]) ?: break
                body += m.groupValues[1]
                i++
            }
            return MdBlock.Quote(Blocks(body).parse())
        }

        private fun list(ordered: Boolean): MdBlock {
            val items = ArrayList<List<MdBlock>>()
            var start = 1
            val markerIndent = indent(lines[i])
            while (i < lines.size) {
                val m = ITEM.matchEntire(lines[i]) ?: break
                if (m.groupValues[2].first().isDigit() != ordered || indent(lines[i]) > markerIndent + 1) break
                if (items.isEmpty() && ordered) start = m.groupValues[2].dropLast(1).toInt()
                val spaces = m.groupValues[3].length
                val content = m.groupValues[1].length + m.groupValues[2].length + if (spaces in 1..4) spaces else 1
                val body = arrayListOf(m.groupValues[4])
                i++
                while (i < lines.size) {
                    val l = lines[i]
                    if (l.isBlank()) {
                        // A blank line ends the item unless the next line is indented into it.
                        val next = lines.getOrNull(i + 1)
                        if (next != null && next.isNotBlank() && indent(next) >= content) { body += ""; i++; continue }
                        break
                    }
                    val ind = indent(l)
                    val child = ind >= content || (ind > markerIndent && ITEM.matches(l))
                    when {
                        child -> body += l.drop(minOf(ind, content))
                        // A wrapped line of the item's own text ("lazy" continuation).
                        body.last().isNotBlank() && !startsBlock(l, i) -> body += l.trimStart()
                        else -> break
                    }
                    i++
                }
                items += Blocks(body).parse()
                // Blank lines between items keep the list going.
                var j = i
                while (j < lines.size && lines[j].isBlank()) j++
                if (j > i && j < lines.size && ITEM.matches(lines[j]) && indent(lines[j]) <= markerIndent + 1) i = j
            }
            return MdBlock.ListBlock(ordered, start, items)
        }

        private fun paragraph(): MdBlock {
            val body = arrayListOf(lines[i].trim())
            i++
            while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines[i], i, inParagraph = true)) {
                body += lines[i].trim()
                i++
            }
            return MdBlock.Paragraph(inline(body.joinToString("\n")))
        }
    }

    private fun runLength(s: String, at: Int, ch: Char): Int {
        var j = at
        while (j < s.length && s[j] == ch) j++
        return j - at
    }

    /** Start of the next run of exactly [n] backticks at or after [from], or -1. */
    private fun findBackticks(s: String, to: Int, from: Int, n: Int): Int {
        var j = from
        while (j < to) {
            if (s[j] == '`') {
                val len = runLength(s, j, '`')
                if (len == n && j + len <= to) return j
                j += len
            } else j++
        }
        return -1
    }

    private const val PUNCT = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
    private val AUTOLINK = Regex("<(https?://[^\\s<>]+)>")
    private val WEB_LINK = Regex("^(https?://|mailto:)", RegexOption.IGNORE_CASE)
    private val BARE_URL = Regex("https?://[^\\s<>]+")

    private class Inline(val s: String) {
        fun parse(style: MdSpan): List<MdSpan> = parseRange(0, s.length, style)

        private fun parseRange(from: Int, to: Int, style: MdSpan): List<MdSpan> {
            val out = ArrayList<MdSpan>()
            val buf = StringBuilder()
            fun flush() { if (buf.isNotEmpty()) { out += style.copy(text = buf.toString()); buf.clear() } }
            var i = from
            while (i < to) {
                val ch = s[i]
                if (ch == '\\' && i + 1 < to && s[i + 1] in PUNCT) { buf.append(s[i + 1]); i += 2; continue }
                if (ch == '`') {
                    val n = runLength(s, i, '`').coerceAtMost(to - i)
                    val close = findBackticks(s, to, i + n, n)
                    if (close >= 0) {
                        flush()
                        var code = s.substring(i + n, close).replace('\n', ' ')
                        if (code.length > 2 && code.startsWith(" ") && code.endsWith(" ")) code = code.substring(1, code.length - 1)
                        out += style.copy(text = code, code = true)
                        i = close + n
                    } else { buf.append(s, i, i + n); i += n }
                    continue
                }
                if (ch == '<') {
                    val m = AUTOLINK.matchAt(s, i)
                    if (m != null && m.range.last < to) {
                        flush(); out += style.copy(text = m.groupValues[1], url = m.groupValues[1]); i = m.range.last + 1
                        continue
                    }
                }
                if (ch == '[' && style.url == null) {
                    val link = link(i, to)
                    if (link != null) {
                        flush()
                        // Only web and mail links open from the chat; a file path or other scheme keeps just its text.
                        val url = link.second.takeIf { WEB_LINK.containsMatchIn(it) }
                        out += parseRange(i + 1, link.first, if (url != null) style.copy(url = url) else style)
                        i = link.third
                        continue
                    }
                }
                if (ch == 'h' && style.url == null && (i == 0 || !s[i - 1].isLetterOrDigit())) {
                    val m = BARE_URL.matchAt(s, i)
                    if (m != null) {
                        val end = trimUrl(m.value, minOf(m.range.last + 1, to) - i)
                        if (s.substring(i, i + end).substringAfter("://").isNotEmpty()) {
                            flush(); out += style.copy(text = s.substring(i, i + end), url = s.substring(i, i + end)); i += end
                            continue
                        }
                    }
                }
                if (ch == '~' && i + 1 < to && s[i + 1] == '~' && runLength(s, i, '~') == 2) {
                    val close = closer(i + 2, to, '~', 2)
                    if (close > i + 2) {
                        flush(); out += parseRange(i + 2, close, style.copy(strike = true)); i = close + 2
                        continue
                    }
                }
                if (ch == '*' || ch == '_') {
                    val run = runLength(s, i, ch).coerceAtMost(to - i)
                    val emph = emphasis(i, to, ch, run, style)
                    if (emph != null) { flush(); out += emph.first; i = emph.second; continue }
                    buf.append(s, i, i + run); i += run
                    continue
                }
                buf.append(ch)
                i++
            }
            flush()
            return out
        }

        /** Emphasis opened by the [run] of [ch] at [at]: its spans and where parsing resumes, or null if it isn't one. */
        private fun emphasis(at: Int, to: Int, ch: Char, run: Int, style: MdSpan): Pair<List<MdSpan>, Int>? {
            if (run > 3 || !opens(at, run, ch)) return null
            val close = closer(at + run, to, ch, run)
            if (close <= at + run) return null
            val inner = when (run) {
                1 -> style.copy(italic = true)
                2 -> style.copy(bold = true)
                else -> style.copy(bold = true, italic = true)
            }
            return parseRange(at + run, close, inner) to close + run
        }

        // "Word-boundary care": _ never opens or closes inside a word (snake_case) and neither does a single *
        // (2*3*4); and a marker followed by a space doesn't open (a * b).
        private fun intraword(ch: Char, run: Int) = ch == '_' || run == 1

        private fun opens(at: Int, run: Int, ch: Char): Boolean {
            val next = s.getOrNull(at + run) ?: return false
            if (next.isWhitespace()) return false
            val prev = s.getOrNull(at - 1)
            return !(intraword(ch, run) && prev != null && prev.isLetterOrDigit())
        }

        private fun closes(at: Int, run: Int, ch: Char): Boolean {
            val prev = s.getOrNull(at - 1) ?: return false
            if (prev.isWhitespace()) return false
            val next = s.getOrNull(at + run)
            return !(intraword(ch, run) && next != null && next.isLetterOrDigit())
        }

        /** The next run of exactly [run] [ch]s in [from, to) that can close, skipping code spans and escapes; or -1. */
        private fun closer(from: Int, to: Int, ch: Char, run: Int): Int {
            var j = from
            while (j < to) {
                val c = s[j]
                when {
                    c == '\\' -> { j += 2; continue }
                    c == '`' -> {
                        val n = runLength(s, j, '`')
                        val close = findBackticks(s, to, j + n, n)
                        j = if (close >= 0) close + n else j + n
                        continue
                    }
                    c == ch -> {
                        val len = runLength(s, j, ch).coerceAtMost(to - j)
                        if (len == run && (ch == '~' || closes(j, len, ch))) return j
                        j += len
                        continue
                    }
                }
                j++
            }
            return -1
        }

        /** A `[text](url)` at [at]: (end of text, url, index after the link), or null. */
        private fun link(at: Int, to: Int): Triple<Int, String, Int>? {
            var depth = 0
            var j = at
            var textEnd = -1
            while (j < to) {
                when (s[j]) {
                    '\\' -> j++
                    '[' -> depth++
                    ']' -> { depth--; if (depth == 0) { textEnd = j; break } }
                    '`' -> {
                        val n = runLength(s, j, '`')
                        val close = findBackticks(s, to, j + n, n)
                        if (close >= 0) j = close + n - 1 else j += n - 1
                    }
                }
                j++
            }
            if (textEnd < 0 || textEnd + 1 >= to || s[textEnd + 1] != '(') return null
            var k = textEnd + 2
            var parens = 0
            while (k < to) {
                val c = s[k]
                if (c.isWhitespace()) return null
                if (c == '(') parens++
                if (c == ')') { if (parens == 0) break; parens-- }
                k++
            }
            if (k >= to) return null
            val url = s.substring(textEnd + 2, k).removePrefix("<").removeSuffix(">")
            if (url.isEmpty()) return null
            return Triple(textEnd, url, k + 1)
        }

        /** Length of a bare URL without the sentence punctuation (or closing markup) after it. */
        private fun trimUrl(url: String, max: Int): Int {
            var end = minOf(url.length, max)
            while (end > 0) {
                val c = url[end - 1]
                val unbalanced = c == ')' && url.take(end).count { it == '(' } < url.take(end).count { it == ')' }
                if (c in ".,;:!?'\"*_~" || unbalanced) end-- else break
            }
            return end
        }
    }
}

/** A run of reply text with its inline style; [url] is set for link text. */
data class MdSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val code: Boolean = false,
    val strike: Boolean = false,
    val url: String? = null,
)

enum class MdAlign { START, CENTER, END }

sealed interface MdBlock {
    data class Paragraph(val spans: List<MdSpan>) : MdBlock
    data class Heading(val level: Int, val spans: List<MdSpan>) : MdBlock
    /** Each item is its own blocks: its text, then any nested lists or code under it. */
    data class ListBlock(val ordered: Boolean, val start: Int, val items: List<List<MdBlock>>) : MdBlock
    data class Code(val language: String, val code: String) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data object Rule : MdBlock
    data class Table(val header: List<List<MdSpan>>, val align: List<MdAlign>, val rows: List<List<List<MdSpan>>>) : MdBlock
}
