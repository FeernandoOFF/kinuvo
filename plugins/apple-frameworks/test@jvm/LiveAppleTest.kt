package kinuvo.plugins.apple

import kinuvo.testing.fixedSources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Runs against the real EventKit when `KINUVO_LIVE_APPLE=1`; the process needs an app bundle that holds the permissions. */
val LiveAppleTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a bare process cannot reach them", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            if (System.getenv("KINUVO_LIVE_APPLE") == "1") return@test
            val error = assertFailsWith<AppleException> { Apple(loadAppleSystem(), fixedSources().dispatchers.io).call("reminders.lists") }
            assertEquals("unavailable", error.code)
            assertEquals(UNAVAILABLE, error.message)
        }
    }
}
