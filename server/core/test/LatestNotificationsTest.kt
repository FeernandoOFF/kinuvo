@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.transcript
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

val LatestNotificationsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("slow delivery retains newest transcript pending and final state", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val gate = CompletableDeferred<Unit>()
            val delivered = mutableListOf<ExecutionSnapshot>()
            val notifications = LatestNotifications<String, ExecutionSnapshot>(backgroundScope) { _, value ->
                gate.await()
                delivered.add(value)
            }
            val history = List(2000) { ExecutionMessage("m$it", "assistant", "history $it") }
            notifications.offer("s", ExecutionSnapshot(SessionId("s"), messages = history))
            runCurrent()
            advanceTimeBy(33)
            runCurrent()
            repeat(5000) { token ->
                notifications.offer("s", ExecutionSnapshot(SessionId("s"), ExecutionPhase.Running, history + ExecutionMessage("stream", "assistant", "$token")))
            }
            val pending = ExecutionSnapshot(SessionId("s"), ExecutionPhase.RequiresAction, history + ExecutionMessage("stream", "assistant", "4999"), listOf(PendingInteraction.Unsupported(InteractionId("approval"), "Unsupported")))
            notifications.offer("s", pending)
            gate.complete(Unit)
            runCurrent()
            advanceTimeBy(33)
            runCurrent()
            assertEquals(2, delivered.size)
            assertEquals(pending, delivered.last())
            assertEquals(2001, transcript(delivered.last()).size)
            assertEquals("stream", (transcript(delivered.last()).last() as SessionEntry.AssistantMessage).messageId)
            val final = pending.copy(phase = ExecutionPhase.Idle, pending = emptyList())
            notifications.offer("s", final)
            advanceTimeBy(33)
            runCurrent()
            assertEquals(final, delivered.last())
            notifications.close()
        }
    }
}
