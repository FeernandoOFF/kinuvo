package kinuvo.server

import arrow.core.raise.context.either
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.execution.*
import kinuvo.testing.fixedSources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val PolicyAdmissionLifecycleTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("turns settings and resume recheck gates before executing") {
        runTest {
            val sources = fixedSources()
            val home = TestHome(sources)
            val log = SessionLog(home.store, clock = { sources.clock.now().toEpochMilliseconds() })
            val config = HarnessConnection("c", "Test", ExecutionConnection.Acp(listOf("test")))
            val registry = ExecutionRegistry().also {
                it.save(config)
                it.register(AgentRegistration(home.agent.id, "Test", "c", cwd = "/tmp"))
            }
            var gates = HarnessGates.BuiltIn
            var opens = 0
            var prompts = 0
            val factory = object : ExecutionFactory {
                override fun gates(config: HarnessConnection, mode: String?) = gates
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                    opens++
                    return object : ExecutionSession {
                        override val capabilities = ExecutionCapabilities(resume = true)
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { prompts++; return ExecutionAcceptance() }
                        override suspend fun cancel() {}
                        override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                    }
                }
            }
            val coordinator = ExecutionCoordinator(registry, factory, backgroundScope, log, RoomExecutionRecoveryStore(inMemoryDatabase(Path("unused"))),
                policyAdmission = { _, _, declaration -> Policy(home.agent, home.trustRules).admission(declaration) })
            val session = coordinator.create(home.agent.id)
            gates = HarnessGates.Unproven
            assertFailsWith<ExecutionRejected> { coordinator.send(SendParams(home.agent.id, session.id, "go")) }
            assertFailsWith<ExecutionRejected> { coordinator.clampModes(home.agent, SessionSettings(approvals = "strict"), session.id) }
            coordinator.discard(session.id)
            assertFailsWith<ExecutionRejected> { either<SessionError, ExecutionSnapshot> { coordinator.resume(session.id) } }
            assertEquals(1, opens)
            assertEquals(0, prompts)
            assertTrue(log.entries(home.agent.id, session.id).filterIsInstance<SessionEntry.Notice>().count { it.code == "policy_admission_refused" } >= 3)
            coordinator.close()
        }
    }
}
