package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.screens.*
import kotlin.test.*

val ScreenBudgetTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("subscriptions share a device budget across connections") {
        val budget = ScreenBudget()
        repeat(4) { budget.acquire("device") }
        assertFailsWith<IllegalStateException> { budget.acquire("device") }
        budget.acquire("other-device")
        budget.release("device")
        budget.acquire("device")
    }

}
