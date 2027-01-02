package kinuvo.server.storage

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val ShortTitleTest by testSuite {
    test("titles are one line, cut after a whole word") {
        val words = "a".repeat(29) + " " + "b".repeat(30)
        assertEquals(words, shortTitle(words))
        assertEquals("$words…", shortTitle("$words more"))
        assertEquals("a".repeat(29) + "…", shortTitle(words + "b more"))
        assertEquals("c".repeat(60) + "…", shortTitle("c".repeat(70)))
        assertEquals("one two", shortTitle(" one\n\ntwo "))
    }
}
