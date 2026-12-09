package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.ui.session.*

import kotlin.test.assertEquals

val LineDiffTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("additions only") {
        assertEquals(listOf(true to "", true to "c"), lineDiff("a\nb", "a\nb\n\nc"))
    }

    test("replaced line") {
        assertEquals(listOf(false to "b", true to "B"), lineDiff("a\nb\nc", "a\nB\nc"))
    }

    test("unchanged") {
        assertEquals(emptyList(), lineDiff("a\nb\n", "a\nb"))
    }

    test("first entry") {
        assertEquals(listOf(true to "- Use examples"), lineDiff("", "- Use examples\n"))
    }

    test("last entry removed") {
        assertEquals(listOf(false to "- Likes tea"), lineDiff("- Likes tea\n", ""))
    }
}
