package kinuvo.testing.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertEquals

private class EchoHarness : NativeHarness {
    override fun runner(run: NativeRun): AgentRunner = error("unused")
    override fun modelClient(selection: ModelSelection): ModelClient = error("unused")
    override suspend fun reflect(agentId: AgentId, sessionId: SessionId, turn: ReflectionTurn) {}
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession =
        object : ExecutionSession {
            override val capabilities = ExecutionCapabilities()
            override suspend fun prompt(input: ExecutionInput) = ExecutionAcceptance(input.text)
            override suspend fun cancel() {}
            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
        }
}

val PromptLogTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a recording harness logs prompts reached through open(binding) and submit", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val log = PromptLog()
            val binding = SessionBinding.of(SessionId("s"), object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {}
                override suspend fun commit(entries: List<SessionEntry>) {}
            }, {}, { _, _ -> }, backgroundScope)
            val session = EchoHarness().recording(log).open(BUILT_IN_HARNESS, AgentRegistration(AgentId("a"), "A", "kinuvo"), binding)
            session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            assertEquals(listOf("hi"), log.inputs.map { it.text })
        }
    }
}
