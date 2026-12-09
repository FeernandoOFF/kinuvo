package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.markdown.*
import kotlin.test.*

private class MarkdownDocumentTestFixture {
    fun blocks(source: String) = markdownDocument(source).blocks
    fun inline(source: String) = assertIs<MarkdownBlock.Paragraph>(blocks(source).single()).children
    fun text(value: String) = listOf(MarkdownInline.Text(value))
}

val MarkdownDocumentTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { MarkdownDocumentTestFixture() } asContextForEach {
        test("headings") {
            with(it) {
                for (level in 1..6) assertEquals(MarkdownBlock.Heading(level, text("Title")), blocks("${"#".repeat(level)} Title #").single())
                assertEquals(MarkdownBlock.Heading(1, text("Title")), blocks("Title\n====").single())
                assertEquals(MarkdownBlock.Heading(2, text("Title")), blocks("Title\n----").single())
            }
        }

        test("paragraphs") {
            with(it) {
                assertEquals(listOf(MarkdownBlock.Paragraph(text("one")), MarkdownBlock.Paragraph(text("two"))), blocks("one\n\ntwo"))
            }
        }

        for ((name, source, expected) in listOf(
            Triple("strong", "**bold**", MarkdownInline.Strong(listOf(MarkdownInline.Text("bold")))),
            Triple("emphasis", "*italic*", MarkdownInline.Emphasis(listOf(MarkdownInline.Text("italic")))),
            Triple("strikethrough", "~~gone~~", MarkdownInline.Strikethrough(listOf(MarkdownInline.Text("gone")))),
        )) {
            test(name) { assertEquals(listOf(expected), inline(source)) }
        }

        test("nested formatting") {
            with(it) {
                assertEquals(listOf(MarkdownInline.Emphasis(listOf(MarkdownInline.Strong(text("both"))))), inline("***both***"))
            }
        }

        test("lone marker inside formatting") {
            with(it) {
                assertEquals(listOf(MarkdownInline.Strong(text("2 * 3"))), inline("**2 * 3**"))
            }
        }

        test("unordered list") {
            with(it) {
                val list = assertIs<MarkdownBlock.UnorderedList>(blocks("- one\n- two").single())
                assertEquals(listOf(MarkdownListItem(listOf(MarkdownBlock.Paragraph(text("one")))), MarkdownListItem(listOf(MarkdownBlock.Paragraph(text("two"))))), list.items)
            }
        }

        test("ordered list starts at its number") {
            with(it) {
                val list = assertIs<MarkdownBlock.OrderedList>(blocks("7. seven\n8. eight").single())
                assertEquals(7, list.start)
                assertEquals(2, list.items.size)
            }
        }

        test("nested lists and tasks") {
            with(it) {
                val list = assertIs<MarkdownBlock.UnorderedList>(blocks("- [x] done\n  1. child\n- [ ] next\n- plain").single())
                assertEquals(listOf(true, false, null), list.items.map { it.checked })
                assertEquals(text("done"), assertIs<MarkdownBlock.Paragraph>(list.items[0].blocks[0]).children)
                val nested = assertIs<MarkdownBlock.OrderedList>(list.items[0].blocks[1])
                assertEquals(1, nested.start)
                assertEquals(text("child"), assertIs<MarkdownBlock.Paragraph>(nested.items.single().blocks.single()).children)
            }
        }

        test("block quote") {
            with(it) {
                assertEquals(listOf(MarkdownBlock.BlockQuote(listOf(MarkdownBlock.Paragraph(text("quoted"))))), blocks("> quoted"))
            }
        }

        test("multiline block quote") {
            with(it) {
                assertEquals(listOf(MarkdownBlock.BlockQuote(listOf(MarkdownBlock.Paragraph(text("one") + MarkdownInline.SoftLineBreak + text("two"))))), blocks("> one\n> two"))
            }
        }

        test("fenced code") {
            with(it) {
                assertEquals(listOf(MarkdownBlock.CodeBlock("kotlin", "val x = 1\n\nprint(x)")), blocks("```kotlin\nval x = 1\n\nprint(x)\n```"))
            }
        }

        test("indented code") {
            with(it) {
                assertEquals(listOf(MarkdownBlock.CodeBlock(null, "one\n  two")), blocks("    one\n      two"))
            }
        }

        test("horizontal rule") {
            with(it) {
                assertEquals(listOf(MarkdownBlock.HorizontalRule), blocks("---"))
            }
        }

        test("table alignment and inline cells") {
            with(it) {
                val table = assertIs<MarkdownBlock.Table>(blocks("| a | b | c | d |\n| :--- | :---: | ---: | --- |\n| **x** | y | z | w |").single())
                assertEquals(MarkdownColumnAlignment.entries, table.alignments.let { listOf(it[3], it[0], it[1], it[2]) })
                assertEquals(listOf("a", "b", "c", "d").map { MarkdownTableCell(text(it)) }, table.header.cells)
                assertEquals(listOf(MarkdownInline.Strong(text("x"))), table.rows.single().cells.first().children)
            }
        }

        test("code span spacing") {
            with(it) {
                for ((source, code) in listOf("` x `" to "x", "`  x  `" to " x ", "`   `" to "   ", "`x\ny`" to "x y", "`` `x` ``" to "`x`")) {
                    assertEquals(listOf(MarkdownInline.CodeSpan(code)), inline(source))
                }
            }
        }

        test("links") {
            with(it) {
                assertEquals(listOf(MarkdownInline.Link("https://kinuvo.dev", listOf(MarkdownInline.Strong(text("Kinuvo"))))), inline("[**Kinuvo**](https://kinuvo.dev)"))
            }
        }

        test("autolinks") {
            with(it) {
                for ((source, label, destination) in listOf(Triple("<https://kinuvo.dev>", "https://kinuvo.dev", "https://kinuvo.dev"), Triple("https://kinuvo.dev", "https://kinuvo.dev", "https://kinuvo.dev"), Triple("<a@example.com>", "a@example.com", "mailto:a@example.com"))) {
                    assertEquals(listOf(MarkdownInline.Link(destination, text(label))), inline(source))
                }
            }
        }

        test("image") {
            with(it) {
                assertEquals(listOf(MarkdownInline.Image("alt", "https://kinuvo.dev/a.png")), inline("![alt](https://kinuvo.dev/a.png)"))
            }
        }

        test("soft line break") {
            with(it) {
                assertEquals(text("one") + MarkdownInline.SoftLineBreak + text("two"), inline("one\ntwo"))
            }
        }

        test("hard line break") {
            with(it) {
                for (source in listOf("one  \ntwo", "one\\\ntwo")) assertEquals(text("one") + MarkdownInline.HardLineBreak + text("two"), inline(source))
            }
        }

        test("unclosed formatting stays text") {
            with(it) {
                assertEquals(text("say **hi"), inline("say **hi"))
            }
        }

        test("partial document") {
            with(it) {
                assertEquals(listOf(MarkdownBlock.Paragraph(text("reply")), MarkdownBlock.CodeBlock("kt", "val x =")), blocks("reply\n\n```kt\nval x ="))
            }
        }

        test("reference links") {
            with(it) {
                assertEquals(listOf(MarkdownInline.Link("/docs", text("docs"))), inline("[docs][id]\n\n[id]: /docs"))
            }
        }

        test("escaped text and entities") {
            with(it) {
                assertEquals(text("* & © < &amp;"), inline("\\* &amp; &copy; &lt; &amp;amp;"))
            }
        }

        test("every streaming prefix parses") {
            with(it) {
                val source = "# Reply\n\n- [x] **done**\n  - [next](/docs)\n\n```kt\nval x = `1`\n```"
                for (end in 0..source.length) markdownDocument(source.take(end))
            }
        }

        test("empty document") {
            with(it) {
                assertEquals(emptyList(), blocks(""))
            }
        }
    }
}
