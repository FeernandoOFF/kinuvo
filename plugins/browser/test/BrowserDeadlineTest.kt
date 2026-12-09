package kinuvo.plugins.browser

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.*

val BrowserDeadlineTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a browser timeout is an action error", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val error = assertFailsWith<IllegalStateException> { browserDeadline(100) { delay(1000) } }
            assertTrue(error.message.orEmpty().contains("outcome may be unknown"))
        }
    }

    test("caller cancellation is not converted into an action error", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            assertFailsWith<TimeoutCancellationException> { withTimeout(10) { browserDeadline(100) { delay(1000) } } }
        }
    }
}
