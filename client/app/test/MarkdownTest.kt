package kinuvo.app

import kinuvo.app.MarkdownTestFixture.Buffer

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.markdown.*
import org.intellij.markdown.MarkdownElementTypes.CODE_SPAN
import org.intellij.markdown.MarkdownElementTypes.EMPH
import org.intellij.markdown.MarkdownElementTypes.INLINE_LINK
import org.intellij.markdown.MarkdownElementTypes.ORDERED_LIST
import org.intellij.markdown.MarkdownElementTypes.STRONG
import org.intellij.markdown.MarkdownElementTypes.UNORDERED_LIST
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.flavours.gfm.GFMElementTypes.STRIKETHROUGH
import kotlin.test.*

private class MarkdownTestFixture {
    /** `|` marks the cursor, or `«` and `»` the selection. */
    class Buffer(marked: String) : MarkdownBuffer {
        private val chars = StringBuilder(marked.replace("|", "").replace("«", "").replace("»", ""))
        override val text: CharSequence get() = chars
        override var selectionStart = marked.indexOf('|').takeIf { it >= 0 } ?: marked.indexOf('«')
        override var selectionEnd = marked.indexOf('|').takeIf { it >= 0 } ?: (marked.indexOf('»') - 1)
        override fun replace(start: Int, end: Int, text: CharSequence) { chars.deleteRange(start, end); chars.insert(start, text) }
        override fun select(start: Int, end: Int) { selectionStart = start; selectionEnd = end }
        override fun toString() = if (selectionStart == selectionEnd) chars.toString().let { it.substring(0, selectionStart) + "|" + it.substring(selectionStart) }
            else chars.toString().let { it.substring(0, selectionStart) + "«" + it.substring(selectionStart, selectionEnd) + "»" + it.substring(selectionEnd) }
    }

    fun edited(marked: String, edit: MarkdownBuffer.() -> Unit) = Buffer(marked).apply(edit).toString()
    fun spans(text: String) = markdownSpans(text).map { Triple(it.type.name, text.substring(it.start, it.end), it.isMarker) }
}

val MarkdownTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { MarkdownTestFixture() } asContextForEach {
        test("spans style inline formatting and dim its markers") {
            with(it) {
                assertEquals(
                    listOf(Triple("STRONG", "**hi**", false), Triple("CODE_SPAN", "`ls`", false), Triple("EMPH", "*", true), Triple("EMPH", "*", true),
                        Triple("EMPH", "*", true), Triple("EMPH", "*", true), Triple("BACKTICK", "`", true), Triple("BACKTICK", "`", true)),
                    spans("say **hi** `ls`"),
                )
            }
        }

        test("spans mark link syntax") {
            with(it) {
                val link = spans("see [docs](https://kinuvo.dev)")
                assertEquals(Triple("INLINE_LINK", "[docs](https://kinuvo.dev)", false), link.first())
                assertEquals(listOf("[", "]", "(", "https://kinuvo.dev", ")"), link.filter { it.third }.map { it.second })
            }
        }

        test("spans mark list bullets") {
            with(it) {
                assertEquals(listOf("- ", "- "), spans("- one\n- two").filter { it.first == "LIST_BULLET" }.map { it.second.take(2) })
            }
        }

        test("unclosed formatting is plain text") {
            with(it) {
                assertEquals(emptyList(), spans("say **hi"))
            }
        }

        test("lone star in bold is text") {
            with(it) {
                assertEquals(4, spans("**2 * 3**").count { it.third })
            }
        }

        test("code fences have no inline spans") {
            with(it) {
                assertEquals(emptyList(), spans("```\n**not bold**\n```"))
            }
        }

        test("toggle wraps selection") {
            with(it) {
                assertEquals("say **«hi»**", edited("say «hi»") { toggle(STRONG) })
            }
        }

        test("toggle at cursor inserts markers") {
            with(it) {
                assertEquals("say `|`", edited("say |") { toggle(CODE_SPAN) })
            }
        }

        test("toggle unwraps enclosing formatting") {
            with(it) {
                assertEquals("say «hi» now", edited("say **«hi»** now") { toggle(STRONG) })
            }
        }

        test("toggle unwraps around cursor") {
            with(it) {
                assertEquals("say h|i", edited("say ~~h|i~~") { toggle(STRIKETHROUGH) })
            }
        }

        test("cursor after formatting is outside it") {
            with(it) {
                assertEquals("**hi***|*", edited("**hi**|") { toggle(EMPH) })
            }
        }

        test("active types at cursor") {
            with(it) {
                assertEquals(setOf(STRONG, EMPH), Buffer("**a *b|* c**").activeTypes())
                assertEquals(setOf(UNORDERED_LIST), Buffer("- on|e").activeTypes())
                assertEquals(setOf(ORDERED_LIST, CODE_SPAN), Buffer("1. run `l|s`").activeTypes())
                assertEquals(emptySet(), Buffer("**hi**|").activeTypes())
            }
        }

        test("toggle list makes items") {
            with(it) {
                assertEquals("- «one\n- two»", edited("«one\ntwo»") { toggleList(ordered = false) })
            }
        }

        test("toggle list at cursor changes its line") {
            with(it) {
                assertEquals("1. on|e\ntwo", edited("- on|e\ntwo") { toggleList(ordered = true) })
            }
        }

        test("toggle list numbers selected lines") {
            with(it) {
                assertEquals("«1. one\n2. two»", edited("«- one\ntwo»") { toggleList(ordered = true) })
            }
        }

        test("toggle list removes items") {
            with(it) {
                assertEquals("«one\ntwo»", edited("- «one\n- two»") { toggleList(ordered = false) })
            }
        }

        test("continues bullets") {
            with(it) {
                assertEquals("- one\n- |", edited("- one\n|") { assertTrue(continueList()) })
            }
        }

        test("continues numbers and indent") {
            with(it) {
                assertEquals("  9) one\n  10) |", edited("  9) one\n|") { assertTrue(continueList()) })
            }
        }

        test("continues tasks unchecked") {
            with(it) {
                assertEquals("- [x] done\n- [ ] |", edited("- [x] done\n|") { assertTrue(continueList()) })
            }
        }

        test("empty item ends the list") {
            with(it) {
                assertEquals("- one\n|", edited("- one\n- \n|") { assertTrue(continueList()) })
            }
        }

        test("plain lines dont continue") {
            with(it) {
                assertEquals("one\n|", edited("one\n|") { assertFalse(continueList()) })
            }
        }

        test("code fence lines dont continue") {
            with(it) {
                assertEquals("```\n- one\n|", edited("```\n- one\n|") { assertFalse(continueList()) })
            }
        }
    }
}
