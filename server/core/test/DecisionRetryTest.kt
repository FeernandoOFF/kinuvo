// A real Server runtime on real dispatchers: the decision's retry runs on a backoff that waits out real time.
@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.client.DirectTransport
import kinuvo.harness.*
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.session.*
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.server.rpc.serverRoutes
import kinuvo.testing.RealTime
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

private fun managers() = object : PeerRegistry {
    override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = device
    override fun management(token: String) = true
    override fun toolDevices() = emptyList<ToolDevice>()
    override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "test"
}

private class DecisionRetryFixture {
    val agent = AgentId("external")
    val request = InteractionId("approve")

    suspend fun registry() = ExecutionRegistry().also { registry ->
        registry.save(HarnessConnection("c", "ACP", ExecutionConnection.Acp(listOf("mock"))))
        registry.register(AgentRegistration(agent, "Agent", "c", cwd = "/tmp"))
    }

    fun factory() = object : PortedFactory() {
        override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession = object : PortedSession() {
            override val capabilities = ExecutionCapabilities(cancel = true, approvals = true)
            override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
                binding.scope.launch {
                    binding.broker.ask(PendingInteraction.HarnessApproval(request, "Deploy", null, listOf(ExternalApprovalOption("yes", "Allow", "allow_once"))))
                    binding.events.emit(HarnessEvent.TurnTerminal(requireNotNull(input.runId), RunEndOutcome.Completed))
                }
                return ExecutionAcceptance()
            }
        }
    }

    /** Answers the Approval with a first decision write that fails, after landing when [landed]; returns the writes tried and the decisions logged. */
    suspend fun decide(landed: Boolean): Pair<Int, Int> = coroutineScope {
        val fixture = RuntimeFixture()
        val runtime = fixture.runtime()
        var writes = 0
        fixture.appends = { entry, write ->
            if (entry is SessionEntry.InteractionResolved && ++writes == 1) {
                if (landed) write()
                throw IllegalStateException("Store unavailable")
            }
            write()
        }
        val server = ServerRuntime(runtime, managers(), serverRoutes(), executionRegistry = registry(), executionFactory = factory(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
        val transport = DirectTransport(server.operations, "test", backgroundScoped = true)
        suspend fun <P, R> call(method: RequestType<P, R>, params: P): R {
            val response = server.operations.reply(method, params, Credential("test"), transport.connectedStream.value)
            assertTrue(response.ok, response.toString())
            return ProtocolJson.decodeFromJsonElement(method.result, response.payload)
        }
        server.start()
        try {
            val id = call(SessionOperations.Create, AgentRef(agent)).id
            call(ChatOperations.Send, SendParams(agent, id, "deploy"))
            val asked = withContext(Dispatchers.Default) { withTimeout(10_000) { while (runtime.log.pending(id).isEmpty()) delay(10); runtime.log.pending(id).single().id } }
            assertTrue(call(SessionOperations.Respond, RespondParams(id, asked, InteractionAnswer.Harness(buildJsonObject { put("optionId", "yes") }))))
            withContext(Dispatchers.Default) {
                withTimeout(10_000) { while (runtime.log.entries(agent, id).none { it is SessionEntry.RunEnded }) delay(10) }
                if (landed) {
                    val checked = CompletableDeferred<Unit>()
                    fixture.reads = { checked.complete(Unit) }
                    withTimeout(10_000) { checked.await() }
                } else withTimeout(10_000) { while (!runtime.log.decided(id, asked.value)) delay(10) }
            }
            writes to runtime.log.entries(agent, id).count { it is SessionEntry.InteractionResolved }
        } finally { server.close() }
    }
}

val DecisionRetryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a decision whose first write fails is retried and logged once") {
        assertEquals(2 to 1, DecisionRetryFixture().decide(landed = false))
    }

    test("a decision whose write landed but reported failure is not logged twice") {
        assertEquals(1 to 1, DecisionRetryFixture().decide(landed = true))
    }
}
