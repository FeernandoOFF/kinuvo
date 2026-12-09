package kinuvo.plugins.browser

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.test.*

val BrowserObservationTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("references require the exact capture and control generation") {
        val observation = BrowserObservation()
        assertFailsWith<IllegalStateException> { observation.requireReference("first", 0) }
        observation.capture("first", 0)
        observation.requireReference("first", 0)
        assertFailsWith<IllegalArgumentException> { observation.requireReference("other", 0) }
        assertFailsWith<IllegalStateException> { observation.requireReference("first", 1) }
        observation.capture("second", 2)
        assertFailsWith<IllegalArgumentException> { observation.requireReference("first", 2) }
        observation.requireReference("second", 2)
        observation.invalidate()
        assertFailsWith<IllegalStateException> { observation.requireGeneration(2) }
    }
}
