// Latches order concurrent broker callbacks on real Server threads.
@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionBroker
import kinuvo.harness.ExecutionSink
import kinuvo.harness.ExecutionState
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.session.*
import kinuvo.testing.RealTime
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

val InteractionBatchRaceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a new batch can validate while a sibling broker resolution is still returning") {
        TestServer.start(scenario = { agent("work") }).use { server ->
            val agent = AgentId("work")
            val session = server.startSession(agent).id
            val log = server.harness.log
            val registered = mapOf("A" to CompletableDeferred<InteractionId>(), "B" to CompletableDeferred(), "C" to CompletableDeferred())
            log.onEvent { _, _, event ->
                if (event is AgentEvent.InteractionRequested) {
                    val request = event.interaction as PendingInteraction.Unsupported
                    registered.getValue(request.message).complete(request.id)
                }
            }
            val state = ExecutionState(session, sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { log.publish(agent, session, event) }
                override suspend fun commit(entries: List<SessionEntry>) { log.appendAll(agent, session, entries) }
            })
            val broker = ExecutionBroker(state)
            coroutineScope {
                val askingA = launch { broker.ask(PendingInteraction.Unsupported(InteractionId("a"), "A")); broker.ask(PendingInteraction.Unsupported(InteractionId("c"), "C")) }
                val askingB = launch { broker.ask(PendingInteraction.Unsupported(InteractionId("b"), "B")) }
                val a = withTimeout(5_000) { registered.getValue("A").await() }
                val b = withTimeout(5_000) { registered.getValue("B").await() }
                val atB = CompletableDeferred<Unit>()
                val allowB = CompletableDeferred<Unit>()
                val callback = log.onInteractionResolved
                log.onInteractionResolved = { id, request ->
                    if (request == b) { atB.complete(Unit); allowB.await() }
                    callback(id, request)
                }
                fun answer(id: InteractionId) = RespondParams(session, id, InteractionAnswer.Harness(JsonNull))
                val first = async {
                    server.harness.interactions.respondBatch(session, listOf(answer(a), answer(b)), { open -> open.forEach { broker.validate(it.id, JsonNull) } }) {
                        broker.answer(it.requestId, JsonNull).also { _ -> if (it.requestId == a) registered.getValue("C").await() }
                    }
                }
                withTimeout(5_000) { atB.await() }
                val c = registered.getValue("C").await()
                val validating = CompletableDeferred<Unit>()
                val second = async(start = CoroutineStart.UNDISPATCHED) {
                    server.harness.interactions.respondBatch(session, listOf(answer(c)), { open ->
                        validating.complete(Unit)
                        open.forEach { broker.validate(it.id, JsonNull) }
                    }) { broker.answer(it.requestId, JsonNull) }
                }
                withTimeout(5_000) { validating.await() }
                allowB.complete(Unit)
                withTimeout(5_000) { assertTrue(first.await()); assertTrue(second.await()); askingA.join(); askingB.join() }
            }
        }
    }
    test("a set changed during validation is refused before claiming any answer") {
        TestServer.start(scenario = { agent("work") }).use { server ->
            val agent = AgentId("work")
            val session = server.startSession(agent).id
            val a = PendingInteraction.Unsupported(InteractionId("a"), "A")
            val b = PendingInteraction.Unsupported(InteractionId("b"), "B")
            server.harness.log.publish(agent, session, AgentEvent.InteractionRequested(a))
            var released = false
            val settled = server.harness.interactions.respondBatch(session,
                listOf(RespondParams(session, a.id, InteractionAnswer.Harness(JsonNull))),
                { server.harness.log.publish(agent, session, AgentEvent.InteractionRequested(b)) },
                { released = true; true })
            assertFalse(settled)
            assertFalse(released)
            assertEquals(setOf(a.id, b.id), server.harness.log.pending(session).map { it.id }.toSet())
        }
    }

    test("a timeout claimed before publication refuses the whole batch") {
        TestServer.start(scenario = { agent("work") }).use { server ->
            val agent = AgentId("work")
            val session = server.startSession(agent).id
            val timedOut = CompletableDeferred<Unit>()
            val publish = CompletableDeferred<Unit>()
            val broker = Broker<Map<String, List<String>>?> { id, action ->
                server.harness.interactions.settle(id, action).also { settled ->
                    if (settled) { timedOut.complete(Unit); publish.await() }
                }
            }
            val a = broker.register()
            val b = broker.register()
            for (pending in listOf(a, b)) server.harness.log.publish(agent, session, AgentEvent.InteractionRequested(
                PendingInteraction.Questions(pending.id, ToolCallId(pending.id.value), "Question", emptyList())))
            coroutineScope {
                val timeout = async { a.await(1.milliseconds).also { server.harness.log.publish(agent, session, AgentEvent.InteractionResolved(a.id)) } }
                withTimeout(5_000) { timedOut.await() }
                val answers = listOf(a, b).map { RespondParams(session, it.id, InteractionAnswer.Questions(mapOf("q" to listOf("yes")))) }
                var released = false
                try {
                    assertFalse(server.harness.interactions.respondBatch(session, answers, {}) {
                        released = true
                        broker.respond(it.requestId, (it.answer as InteractionAnswer.Questions).answers)
                    })
                    assertFalse(released)
                    assertTrue(broker.waiting(b.id))
                } finally { publish.complete(Unit) }
                assertNull(withTimeout(5_000) { timeout.await() })
            }
        }
    }

}
