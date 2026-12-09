package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.session.*

import kinuvo.app.session.Completion
import kinuvo.app.session.CompletionSource
import kinuvo.app.session.findCompletion
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class CompletionsTestFixture {
    val skills = CompletionSource('/', listOf(Completion("review"), Completion("pr-review"), Completion("plan")), startOnly = true)
    val tags = CompletionSource('@', listOf(Completion("ana")))

    fun find(text: String, cursor: Int = text.length) = findCompletion(text, cursor, cursor, listOf(skills, tags))
}

val CompletionsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CompletionsTestFixture() } asContextForEach {
        test("matches trigger word at cursor prefix first") {
            with(it) {
                val q = find("/rev")!!
                assertEquals(listOf("review", "pr-review"), q.matches.map { it.value })
                assertEquals(0 to 4, q.start to q.end)
                assertEquals(listOf("review", "pr-review", "plan"), find("/")!!.matches.map { it.value })
            }
        }

        test("start only sources ignore later words") {
            with(it) {
                assertNull(find("hi /rev"))
                assertEquals("rev", find("  /rev")!!.query)
                assertEquals(3, find("hi @a")!!.start)
            }
        }

        test("replaces whole word and stops at whitespace") {
            with(it) {
                assertEquals(0 to 6, find("/revxx later", 3)!!.let { it.start to it.end })
                assertNull(find("/review "))
                assertNull(findCompletion("/rev", 0, 4, listOf(skills)))
            }
        }
    }
}
