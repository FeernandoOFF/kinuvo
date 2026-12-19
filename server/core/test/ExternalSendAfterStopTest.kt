// A real Server runtime on real dispatchers: the interleaving is forced by an event hook, not by time.
@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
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
import kotlin.test.*

private fun peers() = object : PeerRegistry {
    override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = device
    override fun management(token: String) = false
    override fun toolDevices() = emptyList<ToolDevice>()
    override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "test"
}

val ExternalSendAfterStopTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a send queued while a Stop's run has gone idle but still holds the Session is delivered once it releases") {
        run {
            coroutineScope {
                val agent = AgentId("external")
                val registry = ExecutionRegistry().also { registry ->
                    registry.save(HarnessConnection("c", "ACP", ExecutionConnection.Acp(listOf("mock"))))
                    registry.register(AgentRegistration(agent, "Agent", "c", cwd = "/tmp"))
                }
                val prompts = mutableListOf<String>()
                val second = CompletableDeferred<Unit>()
                val first = CompletableDeferred<Unit>()
                val factory = object : ExecutionFactory {
                    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
                    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession = object : ExecutionSession {
                        private var run: RunId? = null
                        override val capabilities = ExecutionCapabilities(cancel = true)
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                            prompts += input.text
                            run = input.runId
                            if (input.text == "first") first.complete(Unit) else second.complete(Unit)
                            return ExecutionAcceptance()
                        }
                        override suspend fun cancel() { state.boundSink().publish(AgentEvent.RunFinished(requireNotNull(run), cancelled = true)) }
                        override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                    }
                }
                val fixture = RuntimeFixture()
                val runtime = fixture.runtime()
                val server = ServerRuntime(runtime, peers(), serverRoutes(), executionRegistry = registry, executionFactory = factory, executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
                val transport = DirectTransport(server.operations, "test", backgroundScoped = true)
                val client = KinuvoClient("local:test", "test", transport = transport)
                suspend fun <P, R> call(method: RequestType<P, R>, params: P): R {
                    val response = server.operations.reply(method, params, Credential("test"), transport.connectedStream.value)
                    assertTrue(response.ok, response.toString())
                    return ProtocolJson.decodeFromJsonElement(method.result, response.payload)
                }
                server.start()
                try {
                    client.connect()
                    val id = call(SessionOperations.Create, AgentRef(agent)).id
                    var sent: Job? = null
                    val scope: CoroutineScope = this
                    runtime.log.onEvent { _, _, event ->
                        if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Idle && prompts.size == 1 && sent == null)
                            sent = scope.launch(start = CoroutineStart.UNDISPATCHED) { call(ChatOperations.Send, SendParams(agent, id, "second", delivery = SendDelivery.QueueIfBusy)) }
                    }
                    call(ChatOperations.Send, SendParams(agent, id, "first"))
                    withContext(Dispatchers.Default) { withTimeout(10_000) { first.await() } }
                    call(ChatOperations.Stop, StopParams(id))
                    withContext(Dispatchers.Default) { withTimeout(10_000) { second.await() } }
                    assertEquals(listOf("first", "second"), prompts)
                } finally { server.close(); client.dispose() }
            }
        }
    }
}
