package kinuvo.harness.builtin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

val SearchRepeatTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("ignores punctuation and stop words") {
        assertEquals(setOf("ada", "lovelace"), searchWords("""{"query":"Who is Ada Lovelace?"}"""))
        assertTrue(similarSearch(searchWords("""{"query":"Who is Ada Lovelace?"}"""), searchWords("""{"query":"Ada Lovelace"}""")))
        assertTrue(similarSearch(setOf("a", "b", "c"), setOf("a", "b", "c", "d", "e")))
        assertFalse(similarSearch(setOf("a", "b"), setOf("a", "c")))
        assertFalse(similarSearch(emptySet(), emptySet()))
    }
}
