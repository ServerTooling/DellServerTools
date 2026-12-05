package com.lilayam.dellservertools.core.claude

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MarkdownTest {
    private fun t(text: String) = MdSpan(text)
    private fun para(vararg spans: MdSpan) = MdBlock.Paragraph(spans.toList())
    private fun inline(text: String) = Markdown.inline(text)

    @Test
    fun `plain text is one plain span`() {
        assertEquals(listOf(t("just words")), inline("just words"))
        assertEquals(listOf(para(t("line one\nline two"))), Markdown.parse("line one\nline two"))
        assertEquals(emptyList<MdBlock>(), Markdown.parse("  \n\n"))
    }

    @Test
    fun `bold italic and both`() {
        assertEquals(listOf(t("a "), MdSpan("b", bold = true), t(" c")), inline("a **b** c"))
        assertEquals(listOf(MdSpan("b", bold = true)), inline("__b__"))
        assertEquals(listOf(t("a "), MdSpan("i", italic = true)), inline("a *i*"))
        assertEquals(listOf(MdSpan("i", italic = true), t(".")), inline("_i_."))
        assertEquals(listOf(MdSpan("bi", bold = true, italic = true)), inline("***bi***"))
        assertEquals(
            listOf(MdSpan("bold ", bold = true), MdSpan("both", bold = true, italic = true), MdSpan(" bold", bold = true)),
            inline("**bold *both* bold**"),
        )
        assertEquals(
            listOf(MdSpan("it ", italic = true), MdSpan("b", bold = true, italic = true), MdSpan(" it", italic = true)),
            inline("*it **b** it*"),
        )
        assertEquals(listOf(MdSpan("Note", bold = true), t(": x")), inline("**Note**: x"))
    }

    @Test
    fun `snake_case arithmetic and loose stars stay literal`() {
        assertEquals(listOf(t("use snake_case_names here")), inline("use snake_case_names here"))
        assertEquals(listOf(t("2*3*4 = 24")), inline("2*3*4 = 24"))
        assertEquals(listOf(t("a * b * c")), inline("a * b * c"))
        assertEquals(listOf(t("file_name.py and other_file.py")), inline("file_name.py and other_file.py"))
        assertEquals(listOf(t("** not bold **")), inline("** not bold **"))
    }

    @Test
    fun `unbalanced markers stay literal so nothing is lost`() {
        assertEquals(listOf(t("**half bold")), inline("**half bold"))
        assertEquals(listOf(t("an *open one")), inline("an *open one"))
        assertEquals(listOf(t("`unclosed code")), inline("`unclosed code"))
        assertEquals(listOf(t("~~gone")), inline("~~gone"))
        assertEquals(listOf(t("[text](no-close")), inline("[text](no-close"))
        assertEquals(listOf(t("[just brackets]")), inline("[just brackets]"))
        assertEquals(listOf(t("**bold *x***")), inline("**bold *x***"))
    }

    @Test
    fun `mid-stream text never loses characters`() {
        val full = "Here is **bold**, `code`, a [link](https://example.com/a) and | a | b |\n|---|---|\n| 1 | 2 |"
        // Every prefix of a streaming reply parses, and while markup is open its characters are still there.
        for (n in 0..full.length) {
            val blocks = Markdown.parse(full.take(n))
            if (n in 10..14) assertEquals(listOf(para(t("Here is " + full.substring(8, n)))), blocks)
        }
    }

    @Test
    fun `code spans hold no markup`() {
        assertEquals(listOf(t("run "), MdSpan("**x** _y_", code = true)), inline("run `**x** _y_`"))
        assertEquals(listOf(MdSpan("a ` b", code = true)), inline("`` a ` b ``"))
        // A star inside a code span doesn't close emphasis outside it.
        assertEquals(listOf(MdSpan("a ", italic = true), MdSpan("*", italic = true, code = true), MdSpan(" b", italic = true)),
            inline("*a `*` b*"))
    }

    @Test
    fun `strikethrough and escapes`() {
        assertEquals(listOf(MdSpan("old", strike = true), t(" new")), inline("~~old~~ new"))
        assertEquals(listOf(t("*not italic* and \\ and `x`")), inline("\\*not italic\\* and \\ and \\`x\\`"))
    }

    @Test
    fun `links bare urls and autolinks`() {
        assertEquals(listOf(t("see "), MdSpan("docs", url = "https://example.com/docs")),
            inline("see [docs](https://example.com/docs)"))
        assertEquals(listOf(MdSpan("the ", url = "https://example.com"), MdSpan("API", bold = true, url = "https://example.com")),
            inline("[the **API**](https://example.com)"))
        assertEquals(listOf(t("go to "), MdSpan("https://example.com/x?y=1", url = "https://example.com/x?y=1"), t(".")),
            inline("go to https://example.com/x?y=1."))
        assertEquals(listOf(t("("), MdSpan("http://example.com", url = "http://example.com"), t(")")),
            inline("(http://example.com)"))
        assertEquals(listOf(MdSpan("Wiki", url = "https://en.wikipedia.org/wiki/A_(b)")),
            inline("[Wiki](https://en.wikipedia.org/wiki/A_(b))"))
        assertEquals(listOf(MdSpan("https://example.com", url = "https://example.com")), inline("<https://example.com>"))
        assertEquals(listOf(t("not a link: https://")), inline("not a link: https://"))
        // A path or another scheme isn't opened from the chat, but its text stays.
        assertEquals(listOf(t("see "), MdSpan("Main.kt", code = true)), inline("see [`Main.kt`](src/Main.kt)"))
        assertEquals(listOf(t("x")), inline("[x](intent://evil)"))
        assertEquals(listOf(MdSpan("mail", url = "mailto:someone@example.com")), inline("[mail](mailto:someone@example.com)"))
    }

    @Test
    fun `headings`() {
        assertEquals(
            listOf(MdBlock.Heading(1, listOf(t("Title"))), MdBlock.Heading(3, listOf(t("Sub "), MdSpan("x", code = true)))),
            Markdown.parse("# Title\n### Sub `x` ###"),
        )
        assertEquals(listOf(para(t("#hashtag"))), Markdown.parse("#hashtag"))
        assertEquals(MdBlock.Heading(6, listOf(t("six"))), Markdown.parse("###### six").single())
    }

    @Test
    fun `bullet and numbered lists with nesting`() {
        val blocks = Markdown.parse("- one\n- **two**\n  - nested\n  - also\n* star\n\n1. first\n2. second")
        assertEquals(
            listOf(
                MdBlock.ListBlock(false, 1, listOf(
                    listOf(para(t("one"))),
                    listOf(para(MdSpan("two", bold = true)), MdBlock.ListBlock(false, 1, listOf(
                        listOf(para(t("nested"))), listOf(para(t("also"))),
                    ))),
                    listOf(para(t("star"))),
                )),
                MdBlock.ListBlock(true, 1, listOf(listOf(para(t("first"))), listOf(para(t("second"))))),
            ),
            blocks,
        )
    }

    @Test
    fun `numbered list keeps its start, wrapped lines and blank lines between items`() {
        val list = Markdown.parse("3. three\nstill three\n\n4. four\n   - sub under four").single() as MdBlock.ListBlock
        assertTrue(list.ordered)
        assertEquals(3, list.start)
        assertEquals(listOf(para(t("three\nstill three"))), list.items[0])
        assertEquals(2, list.items[1].size)
        // Nested two spaces under "1." (less than its text's indent) still nests.
        val loose = Markdown.parse("1. a\n  - b").single() as MdBlock.ListBlock
        assertEquals(MdBlock.ListBlock(false, 1, listOf(listOf(para(t("b"))))), loose.items[0][1])
    }

    @Test
    fun `a number that only looks like a list doesn't break a paragraph`() {
        assertEquals(listOf(para(t("It shipped in\n2024. Then it grew."))), Markdown.parse("It shipped in\n2024. Then it grew."))
        assertEquals(2, Markdown.parse("Steps:\n1. go").size)
    }

    @Test
    fun `fenced code blocks keep their text raw`() {
        val blocks = Markdown.parse("Run:\n```bash\necho **hi** | wc\n  indented\n```\nDone")
        assertEquals(
            listOf(para(t("Run:")), MdBlock.Code("bash", "echo **hi** | wc\n  indented"), para(t("Done"))),
            blocks,
        )
        assertEquals(MdBlock.Code("", "x"), Markdown.parse("~~~\nx\n~~~").single())
        // Still streaming: the open block runs to the end rather than flickering back to text.
        assertEquals(MdBlock.Code("kotlin", "val a = 1"), Markdown.parse("```kotlin\nval a = 1").single())
        // A list item's code block.
        val item = (Markdown.parse("- step\n\n  ```\n  make\n  ```").single() as MdBlock.ListBlock).items.single()
        assertEquals(listOf(para(t("step")), MdBlock.Code("", "make")), item)
    }

    @Test
    fun `blockquotes and rules`() {
        assertEquals(
            listOf(MdBlock.Quote(listOf(para(t("quoted "), MdSpan("text", italic = true)), MdBlock.ListBlock(false, 1,
                listOf(listOf(para(t("item"))))))), MdBlock.Rule, para(t("after"))),
            Markdown.parse("> quoted *text*\n> - item\n---\nafter"),
        )
        assertEquals(listOf(MdBlock.Rule, MdBlock.Rule), Markdown.parse("***\n\n_ _ _"))
    }

    @Test
    fun `tables with alignment and inline markup in cells`() {
        val table = Markdown.parse(
            "| Name | `cmd` | Size |\n|:-----|:---:|---:|\n| **a** | `x \\| y` | 1 |\n| b | `a|b` |\n",
        ).single() as MdBlock.Table
        assertEquals(listOf(listOf(t("Name")), listOf(MdSpan("cmd", code = true)), listOf(t("Size"))), table.header)
        assertEquals(listOf(MdAlign.START, MdAlign.CENTER, MdAlign.END), table.align)
        assertEquals(listOf(listOf(MdSpan("a", bold = true)), listOf(MdSpan("x | y", code = true)), listOf(t("1"))), table.rows[0])
        // A pipe inside code doesn't split the cell, and a short row is padded to the header's width.
        assertEquals(listOf(listOf(t("b")), listOf(MdSpan("a|b", code = true)), emptyList()), table.rows[1])
        // Without outer pipes too.
        val bare = Markdown.parse("a | b\n--- | ---\n1 | 2").single() as MdBlock.Table
        assertEquals(listOf(listOf(listOf(t("1")), listOf(t("2")))), bare.rows)
    }

    @Test
    fun `a header row without its alignment row yet is still text`() {
        assertEquals(listOf(para(t("| a | b |"))), Markdown.parse("| a | b |"))
        assertEquals(listOf(para(t("| a | b |\n|---|---|---|"))), Markdown.parse("| a | b |\n|---|---|---|"))
    }

    @Test
    fun `a real reply`() {
        val reply = """
            ## Summary

            I fixed the **login bug** in `auth.py` — see [the PR](https://example.com/pr/1).

            | File | Change |
            |------|--------|
            | `auth.py` | token refresh |
            | `test_auth.py` | 2 new tests |

            Next steps:
            1. Run the tests:
               ```bash
               pytest -q
               ```
            2. Deploy with `make deploy`
               - check the *logs*

            > Note: snake_case_names were kept.
        """.trimIndent()
        val blocks = Markdown.parse(reply)
        assertEquals(6, blocks.size, blocks.toString())
        assertEquals(MdBlock.Heading(2, listOf(t("Summary"))), blocks[0])
        val p = blocks[1] as MdBlock.Paragraph
        assertTrue(MdSpan("login bug", bold = true) in p.spans)
        assertTrue(MdSpan("the PR", url = "https://example.com/pr/1") in p.spans)
        val table = blocks[2] as MdBlock.Table
        assertEquals(2, table.rows.size)
        assertEquals(listOf(MdSpan("test_auth.py", code = true)), table.rows[1][0])
        assertEquals(para(t("Next steps:")), blocks[3])
        val list = blocks[4] as MdBlock.ListBlock
        assertEquals(listOf(para(t("Run the tests:")), MdBlock.Code("bash", "pytest -q")), list.items[0])
        assertEquals(
            MdBlock.ListBlock(false, 1, listOf(listOf(para(t("check the "), MdSpan("logs", italic = true))))),
            list.items[1][1],
        )
        assertEquals(MdBlock.Quote(listOf(para(t("Note: snake_case_names were kept.")))), blocks[5])
    }
}
