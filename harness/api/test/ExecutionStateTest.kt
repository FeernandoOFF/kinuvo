package kinuvo.harness

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*

val ExecutionStateTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("sink rejects stale and lost writes and commits before completion", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val operations = mutableListOf<String>()
            val state = ExecutionState(SessionId("s"), generation = "g", sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { operations += event::class.simpleName.orEmpty() }
                override suspend fun commit(entries: List<SessionEntry>) { operations += "commit" }
            })
            val sink = state.boundSink()
            assertFailsWith<IllegalStateException> { state.boundSink("old").commit(emptyList()) }
            sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
            val entry = SessionEntry.AssistantMessage("done", "m")
            sink.publish(AgentEvent.ExecutionEntryChanged(entry))
            assertFailsWith<IllegalStateException> { sink.publish(AgentEvent.RunFinished(RunId("turn"))) }
            sink.commit(listOf(entry))
            sink.publish(AgentEvent.RunFinished(RunId("turn")))
            assertEquals(listOf("commit", "RunFinished"), operations.takeLast(2))
            assertTrue(state.live().entries.isEmpty())
            state.lost()
            assertFailsWith<IllegalStateException> { sink.commit(listOf(entry)) }
            assertFailsWith<IllegalStateException> { state.message(ExecutionMessage("late", "assistant", "late")) }
        }
    }

    test("delegated count includes only top-level starts through a delegated sink", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"), generation = "g", sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {}
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            val own = state.boundSink()
            val endpoint = state.boundSink(delegated = true)
            own.publish(AgentEvent.ToolCallStart(ToolCallId("own"), "Bash", "{}"))
            endpoint.publish(AgentEvent.ToolCallStart(ToolCallId("script"), "script", "{}"))
            endpoint.publish(AgentEvent.ToolCallStart(ToolCallId("nested"), "probe", "{}", rootToolCallId = ToolCallId("script")))
            assertEquals(1, state.delegatedToolCount())
            assertTrue(state.hasStartedTool())
        }
    }

    test("initial idle has no completion and same text is not identity", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<AgentEvent>()
            val state = ExecutionState(SessionId("s"), sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { events += event }
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            state.update(ExecutionPhase.Idle)
            assertTrue(events.isEmpty())
            state.message(ExecutionMessage("local:one", "user", "same"))
            state.message(ExecutionMessage("source", "user", "same"))
            assertEquals(2, state.snapshot().messages.size)
        }
    }

    test("broker validation leaves every request open", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"))
            val broker = ExecutionBroker(state)
            val request = async { broker.ask(PendingInteraction.Unsupported(InteractionId("source"), "Wait")) { require(it != JsonNull) } }
            runCurrent()
            val id = state.snapshot().pending.single().id
            assertFailsWith<IllegalArgumentException> { broker.validate(id, JsonNull) }
            assertEquals(id, state.snapshot().pending.single().id)
            assertFalse(request.isCompleted)
            val value = JsonPrimitive("yes")
            broker.validate(id, value)
            assertFalse(request.isCompleted)
            assertTrue(broker.answer(id, value))
            assertEquals(value, request.await())
        }
    }

    test("broker mints generation owned tokens and claims once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"))
            val broker = ExecutionBroker(state)
            val request = PendingInteraction.Unsupported(InteractionId("wire"), "Unsupported")
            val waiting = async { broker.ask(request) }
            runCurrent()
            val pending = state.snapshot().pending.single()
            assertNotEquals(InteractionId("wire"), pending.id)
                    assertFalse(broker.answer(InteractionId("wire"), JsonNull))
            assertTrue(broker.answer(pending.id, JsonNull))
            assertFalse(broker.answer(pending.id, JsonNull))
            assertEquals(JsonNull, waiting.await())
            val replacement = ExecutionBroker(ExecutionState(SessionId("s")))
            assertFalse(replacement.answer(pending.id, JsonNull))
            broker.lost()
            assertFailsWith<IllegalStateException> { broker.ask(request) }
        }
    }
}
