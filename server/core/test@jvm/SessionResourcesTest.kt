package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.harness.builtin.NativeExecutionFactory
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.model.ModelTier
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.tools.ToolService
import kinuvo.server.execution.Admission
import kinuvo.testing.fixedSources
import kinuvo.testing.harness.ModelScript
import kinuvo.testing.testClock
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val SessionResourcesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a Session's built-in session opens once, and every turn resolves its model and tools anew", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val script = ModelScript().apply { reply("done") }
            val selections = mutableListOf<String>()
            val toolSets = mutableListOf<ToolService>()
            val host = object : NativeHarnessHost {
                override val sources = fixedSources()
                override suspend fun run(agentId: AgentId, sessionId: SessionId, input: ExecutionInput): NativeRun {
                    val turn = selections.size + 1
                    val agent = fixture.agent.copy(config = fixture.agent.config.copy(model = "model-$turn"))
                    selections += agent.config.model
                    val service = ToolService(emptyList()).also { toolSets += it }
                    return NativeRun(agent, fixture.store, ModelSelection(agent.config, null), service, service, profile = ModelProfile.of(ModelTier.Frontier))
                }
                override suspend fun reflection(agentId: AgentId, sessionId: SessionId): NativeReflection = error("No Reflection")
            }
            val native = NativeExecutionFactory(host, modelFactory = { script.model })
            var opens = 0
            var closes = 0
            val factory = object : ExecutionFactory by native {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
                    opens++
                    val opened = native.open(config, registration, binding)
                    return object : ExecutionSession by opened {
                        override suspend fun submit(input: ExecutionInput, steering: SteeringSource) = opened.submit(input, steering)
                        override suspend fun close() { closes++; opened.close() }
                    }
                }
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            assertEquals(0, selections.size)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("first"))).job.join()
            assertEquals(listOf("model-1"), selections)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("second"))).job.join()
            assertEquals(listOf("model-1", "model-2"), selections)
            assertEquals(2, toolSets.distinct().size)
            assertEquals(1, opens)
            assertEquals(0, closes)
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), entries.filterIsInstance<SessionEntry.RunEnded>().map { it.outcome })
            assertEquals(2, entries.filterIsInstance<SessionEntry.AssistantMessage>().size)
            runs.evict(session.id)
            testScheduler.runCurrent()
            assertEquals(1, closes)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("third"))).job.join()
            assertEquals(2, opens)
            runs.shutdown()
            assertEquals(2, closes)
            assertTrue(runs.sessions().isEmpty())
        }
    }
}
