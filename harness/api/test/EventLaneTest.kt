package kinuvo.harness

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlin.test.*

private fun started(n: Int) = HarnessEvent.TurnStarted(RunId("r$n"))

val EventLaneTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("events arrive in order from a send that never suspends", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val seen = mutableListOf<HarnessEvent>()
            val lane = EventLane { seen += it }.also { it.start(backgroundScope) }
            repeat(3) { lane.send(started(it)) }
            runCurrent()
            assertEquals<List<HarnessEvent>>(List(3) { started(it) }, seen)
        }
    }

    test("a failing lane or one that cancels its own send drops that event and goes on", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val seen = mutableListOf<HarnessEvent>()
            val lane = EventLane(HarnessSink { event ->
                when ((event as HarnessEvent.TurnStarted).runId?.value) { "r0" -> error("lane failed"); "r1" -> throw CancellationException("lane"); else -> { seen += event } }
                Unit
            }).also { it.start(backgroundScope) }
            repeat(3) { lane.send(started(it)) }
            runCurrent()
            assertEquals<List<HarnessEvent>>(listOf(started(2)), seen)
        }
    }

    test("closing sends nothing that was still buffered", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val gate = CompletableDeferred<Unit>()
            val seen = mutableListOf<HarnessEvent>()
            val lane = EventLane(HarnessSink { event -> seen += event; withContext(NonCancellable) { gate.await() } }).also { it.start(backgroundScope) }
            repeat(3) { lane.send(started(it)) }
            runCurrent()
            lane.close()
            gate.complete(Unit)
            runCurrent()
            assertEquals(1, seen.size)
        }
    }

    test("a lane that never returns is released when the lane closes", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            var released = false
            val lane = EventLane { try { awaitCancellation() } finally { released = true } }.also { it.start(backgroundScope) }
            lane.send(HarnessEvent.TurnTerminal(RunId("r"), RunEndOutcome.Completed))
            runCurrent()
            lane.close()
            runCurrent()
            assertTrue(released)
        }
    }

    test("cancelling the scope before the consumer first runs still closes the lane", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
            val delivered = mutableListOf<HarnessEvent>()
            val lane = EventLane { delivered += it }.also { it.start(scope) }
            assertTrue(lane.send(started(0)))
            scope.cancel()
            runCurrent()
            assertTrue(delivered.isEmpty())
            assertFalse(lane.send(started(1)))
        }
    }
}
