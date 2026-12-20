@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.testing.RealTime
import kinuvo.testing.fixedSources
import kinuvo.testing.testClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

private suspend fun stopping(endsCancelled: Boolean, check: suspend (List<SessionEntry.RunEnded>) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val log = SessionLog(TestHome(fixedSources()).store, clock = testClock)
        val prompted = Channel<Unit>(Channel.UNLIMITED)
        val factory = object : ExecutionFactory {
            override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
            override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                var run: RunId? = null
                return object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities(cancel = true)
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { run = input.runId; prompted.send(Unit); return ExecutionAcceptance() }
                    override suspend fun cancel() { if (endsCancelled) state.boundSink().publish(AgentEvent.RunFinished(requireNotNull(run), cancelled = true)) }
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
        }
        val registry = ExecutionRegistry().also {
            it.save(HarnessConnection("c", "ACP", ExecutionConnection.Acp(listOf("mock"))))
            it.register(AgentRegistration(AgentId("a"), "Agent", "c", cwd = "/tmp"))
        }
        val fixture = ExternalFixture(registry, factory, scope, log, testExecutionRecovery(), grace = 300.milliseconds)
        val id = fixture.send(SendParams(AgentId("a"), null, "go")).sessionId
        withTimeout(5_000) { prompted.receive() }
        withTimeout(5_000) { fixture.runs.shutdown() }
        fixture.close()
        check(log.entries(AgentId("a"), id).filterIsInstance<SessionEntry.RunEnded>())
    } finally { scope.cancel() }
}

val ExternalGracefulStopTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a graceful stop ends an external run Cancelled once its harness ends the turn within the grace") {
        stopping(endsCancelled = true) { ended -> assertEquals(listOf(RunEndOutcome.Cancelled), ended.map { it.outcome }) }
    }

    test("a graceful stop seals an external run Failed interrupted when its harness doesn't end the turn by the deadline") {
        stopping(endsCancelled = false) { ended -> assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Failed("interrupted")), ended.map { it.outcome }) }
    }
}
