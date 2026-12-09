package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.*
import kinuvo.server.execution.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.json.JsonNull
import kotlin.test.*

val ExecutionStateTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("working folders follow execution host path rules") {
        assertTrue(absoluteExecutionPath("/work", Platform.MacOS))
        assertFalse(absoluteExecutionPath("C:/work", Platform.MacOS))
        assertTrue(absoluteExecutionPath("C:/work", Platform.Windows))
        assertTrue(absoluteExecutionPath("C:\\work", Platform.Windows))
        assertTrue(absoluteExecutionPath("\\\\server\\share\\work", Platform.Windows))
        assertFalse(absoluteExecutionPath("C:work", Platform.Windows))
        assertFalse(absoluteExecutionPath("/work", Platform.Windows))
        assertFalse(absoluteExecutionPath("//server", Platform.Windows))
    }

    test("acceptance is not completion and replay is keyed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"))
            state.update(ExecutionPhase.Running)
            state.message(ExecutionMessage("m", "assistant", "hello"))
            state.accepted()
            assertEquals(ExecutionPhase.Running, state.snapshot().phase)
            state.message(ExecutionMessage("m", "assistant", "hello world"))
            state.message(ExecutionMessage("m", "assistant", "hello world"))
            assertEquals(listOf(ExecutionMessage("m", "assistant", "hello world")), state.snapshot().messages)
            state.update(ExecutionPhase.Idle, "end_turn")
            assertEquals("end_turn", state.snapshot().stopReason)
        }
    }

    test("reconnect retains questions and only one client claims answer", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"))
            state.request(PendingInteraction.Unsupported(InteractionId("q"), "Unsupported"))
            state.update(ExecutionPhase.RequiresAction)
            assertEquals(InteractionId("q"), state.snapshot().pending.single().id)
            val claims = List(10) { async { state.resolve(InteractionId("q")) } }.awaitAll()
            assertEquals(1, claims.count { it })
            state.request(PendingInteraction.Unsupported(InteractionId("q"), "Unsupported"))
            assertTrue(state.snapshot().pending.isEmpty())
        }
    }

    test("broker survives device reconnect and resolves once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"))
            val broker = ExecutionBroker(state)
            val waiting = async { broker.ask(PendingInteraction.Unsupported(InteractionId("a"), "Unsupported")) }
            testScheduler.runCurrent()
            val token = state.snapshot().pending.single().id
            assertNotEquals(InteractionId("a"), token)
            assertTrue(broker.answer(token, JsonNull))
            assertFalse(broker.answer(token, JsonNull))
            assertEquals(JsonNull, waiting.await())
            broker.lost()
            assertFailsWith<IllegalStateException> { broker.ask(PendingInteraction.Unsupported(InteractionId("b"), "Unsupported")) }
        }
    }

    test("loss never finishes successfully or accepts stale answers", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"))
            state.update(ExecutionPhase.Running)
            state.request(PendingInteraction.Unsupported(InteractionId("a"), "Unsupported"))
            state.lost()
            assertEquals(ExecutionPhase.Lost, state.snapshot().phase)
            assertNull(state.snapshot().stopReason)
            assertFalse(state.resolve(InteractionId("a")))
            assertFailsWith<IllegalStateException> { state.update(ExecutionPhase.Idle, "end_turn") }
        }
    }

    test("remote selection is explicit and registration does not imply online", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val registry = ExecutionRegistry()
            val remote = HarnessConnection("r", "Remote", ExecutionConnection.Remote("server"))
            registry.save(remote)
            registry.register(AgentRegistration(AgentId("local-id"), "Agent", "r", remoteAgentId = "agent"))
            assertFailsWith<IllegalStateException> { registry.route(AgentId("local-id")) }
            registry.negotiated("r", ExecutionCapabilities(resume = false))
            assertEquals(remote, registry.route(AgentId("local-id")))
            assertFailsWith<IllegalArgumentException> { registry.removeConnection("r") }
            registry.offline("r", "Disconnected")
            assertFailsWith<IllegalStateException> { registry.route(AgentId("local-id")) }
            assertFalse(registry.catalog().connections.single().capabilities.resume)
        }
    }
}
