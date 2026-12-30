package kinuvo.harness

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals

val StallWatchTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("only a quiet spell with no excuse is a stall, and it is reported once") {
        with(testScope) {
            var excused = false
            var stalls = 0
            val watch = StallWatch(1_000)
            backgroundScope.launch { watch.watch({ excused }) { stalls++ } }
            runCurrent()
            advanceTimeBy(900)
            watch.beat()
            advanceTimeBy(900)
            assertEquals(0, stalls)
            excused = true
            advanceTimeBy(5_000)
            assertEquals(0, stalls)
            excused = false
            advanceTimeBy(1_001)
            assertEquals(1, stalls)
            advanceTimeBy(10_000)
            assertEquals(1, stalls)
            watch.beat()
            advanceTimeBy(1_001)
            assertEquals(2, stalls)
        }
    }
}
