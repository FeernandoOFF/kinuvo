@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.client

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import arrow.resilience.Schedule
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class ReconnectBackoffTestFixture {

}

val ReconnectBackoffTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ReconnectBackoffTestFixture() } asContextForEach {
        test("network return interrupts backoff", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var attempts = 0
                    val f = ClientHttpFixture(StandardTestDispatcher(testScheduler))
                    f.bootstrap = { attempts++; error("offline") }
                    val client = KinuvoClient("https://test", "Device", dispatcher = StandardTestDispatcher(testScheduler), transport = f.transport())
                    val connecting = async { client.connect(retry = true) }
                    try {
                        runCurrent()
                        assertEquals(1, attempts)
                        client.reconnectNow()
                        runCurrent()
                        assertEquals(2, attempts)
                    } finally { connecting.cancel(); client.dispose(); f.close() }
                }
            }
        }

        test("waits grow and stay under ten seconds") {
            with(it) {
                var step = ReconnectBackoff.step
                val waits = mutableListOf<Duration>()
                repeat(12) {
                    val next = step(Unit) as Schedule.Decision.Continue
                    waits += reconnectWait(next.delay)
                    step = next.step
                }
                assertTrue(waits.first() in 250.milliseconds..500.milliseconds, "first wait ${waits.first()}")
                assertTrue(waits.all { it <= 10.seconds }, "waits $waits")
                assertTrue(waits.last() >= 5.seconds, "waits $waits")
                assertTrue(waits[3] > waits[0], "waits $waits")
            }
        }
    }
}
