package kinuvo.harness.builtin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.test.assertEquals

val ModelTextTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("take whole never splits a surrogate pair") {
        assertEquals("a", "a😀b".takeWhole(2))
        assertEquals("a😀", "a😀b".takeWhole(3))
        assertEquals("a😀b", "a😀b".takeWhole(10))
        assertEquals("", "😀".takeWhole(1))
    }
}
