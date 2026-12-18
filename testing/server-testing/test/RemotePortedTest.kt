@file:RealTime

package kinuvo.testing.server

import kinuvo.testing.RealTime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.serialization.json.JsonElement
import kinuvo.gateways.http.HttpGateway
import kinuvo.gateways.http.httpGateway
import kinuvo.testing.testNow
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.client.KinuvoClient
import kinuvo.harness.*
import kinuvo.server.remote.SdkRemote
import kinuvo.harness.remote.RemoteExecutionFactory
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.gatewayCredential
import kinuvo.server.gatewayPeer
import kinuvo.server.DeviceAuth
import kinuvo.server.NetworkListener
import kinuvo.server.ServerRuntime
import kinuvo.server.execution.RemoteLinks
import kinuvo.server.execution.RoomExecutionRecoveryStore
import kinuvo.server.execution.RoomInboxJournal
import kinuvo.server.rpc.serverRoutes
import kinuvo.server.Call
import kinuvo.server.Routes
import kotlinx.coroutines.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

private class Source(val server: TestServer, val directory: java.io.File) : AutoCloseable {
    private val gatewayScope = CoroutineScope(SupervisorJob() + server.harness.sources.dispatchers.default)
    lateinit var runtime: ServerRuntime
    lateinit var listener: NetworkListener
    lateinit var manager: KinuvoClient
    lateinit var url: String
    val viewOpened = CompletableDeferred<Unit>()
    val releaseView = CompletableDeferred<Unit>()
    val requests = CopyOnWriteArrayList<String>()
    val sends = CopyOnWriteArrayList<String?>()
    lateinit var token: String
    val auth = DeviceAuth { testNow() }

    suspend fun start() {
        val links = RemoteLinks({ server.harness.sources.clock.now().toEpochMilliseconds() })
        val table = serverRoutes()
        val routes = object : Routes by table {
            override suspend fun open(call: Call, operation: String, params: JsonElement): Outcome<Flow<ViewUpdate>> = when (val result = table.open(call, operation, params)) {
                is Outcome.Failed -> result
                is Outcome.Ok -> Outcome.Ok(flow {
                    viewOpened.complete(Unit)
                    releaseView.await()
                    emitAll(result.value)
                })
            }
            override suspend fun dispatch(call: Call, operation: String, params: JsonElement): Outcome<JsonElement> {
                requests += operation
                check(operation != "execution.remote.call" && operation != "execution.snapshot") { "Remote must not poll" }
                if (operation == ExecutionOperations.RemoteSend.name) {
                    sends += ProtocolJson.decodeFromJsonElement(ExecutionOperations.RemoteSend.params, params).input.text
                }
                return table.dispatch(call, operation, params)
            }
        }
        val database = requireNotNull(server.harness.database)
        runtime = ServerRuntime(server.harness, auth, routes, "source", remoteLinks = links, executionStorage = RoomExecutionRecoveryStore(database), inboxJournal = RoomInboxJournal(database))
        val gateway = HttpGateway(runtime.operations, gatewayScope, clock = server.harness.sources.clock)
        listener = NetworkListener(runtime, auth, gateway = { admit -> httpGateway(admit, resolve = { gatewayCredential() }, peer = { gatewayPeer() }) { gateway } })
        runtime.start(schedule = false)
        url = "http://127.0.0.1:${listener.start("127.0.0.1", emptyList())}"
        manager = KinuvoClient(url, "manager", pairingCode = auth.pairing(false, true)!!.code).also { it.connect() }
        token = manager.call(ExecutionOperations.Grant, ExposureGrant("link", setOf(AgentId("src"))))
    }

    override fun close() { runCatching { manager.close() }; runBlocking { listener.stop(); gatewayScope.cancel(); runtime.close() }; server.close(); directory.deleteRecursively() }
}

private class Receiving(val scope: CoroutineScope, laneSink: HarnessSink? = null) {
    val lane = mutableListOf<HarnessEvent>()
    val events = mutableListOf<AgentEvent>()
    val committed = mutableListOf<SessionEntry>()
    var failOn: suspend (AgentEvent) -> Throwable? = { null }
    var blockOn: (AgentEvent) -> Boolean = { false }
    val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) { failOn(event)?.let { throw it }; if (blockOn(event)) awaitCancellation(); synchronized(events) { events += event } }
        override suspend fun commit(entries: List<SessionEntry>) { synchronized(committed) { committed += entries } }
    }
    val binding = SessionBinding.of(SessionId("receiving"), sink, laneSink ?: HarnessSink { synchronized(lane) { lane += it } }, object : RunStore {
        private var cursor: RemoteCursor? = null
        override suspend fun append(runId: RunId, entries: List<SessionEntry>) { sink.commit(entries) }
        override suspend fun remoteCursor() = cursor
        override suspend fun commitRemote(commits: List<RemoteCommit>, cursor: RemoteCursor) {
            commits.forEach { sink.commit(it.entries) }
            this.cursor = cursor
        }
    }, scope, policyCeiling = { PolicyCeiling(tolerance = "full") })
    fun lane() = synchronized(lane) { lane.toList() }
    fun events() = synchronized(events) { events.toList() }
    suspend fun until(condition: (List<HarnessEvent>) -> Boolean) = withTimeout(10_000) { while (!condition(lane())) delay(10) }
}

private suspend fun source(script: kinuvo.testing.harness.ModelScript.() -> Unit = {}): Source {
    val server = TestServer.start(script = script, scenario = { agent("src") { it.copy(approvals = "full") } })
    return Source(server, Files.createTempDirectory("remote-ported").toFile()).also { it.start() }
}

private suspend fun Source.open(receiving: Receiving): ExecutionSession {
    val factory = RemoteExecutionFactory(SdkRemote({ SaveRemoteLink("source", url, token) }, "receiver"))
    return factory.open(HarnessConnection("remote", "Remote", ExecutionConnection.Remote("source")), AgentRegistration(AgentId("alias"), "Alias", "remote", remoteAgentId = "src"), receiving.binding)
}

val RemotePortedTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("production factory commits a turn through the Session view without polling") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            val submitting = scope.async(start = CoroutineStart.UNDISPATCHED) {
                session.submit(ExecutionInput("hello", runId = RunId("r1"), submissionId = "one"), SteeringSource.None)
            }
            withTimeout(10_000) { src.viewOpened.await() }
            assertFalse(submitting.isCompleted)
            assertTrue(src.sends.isEmpty())
            src.releaseView.complete(Unit)
            submitting.await()
            receiving.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed)), receiving.lane().filterIsInstance<HarnessEvent.TurnTerminal>())
            assertEquals(listOf("hi there"), receiving.committed.filterIsInstance<SessionEntry.AssistantMessage>().map { it.text })
            assertTrue(ExecutionOperations.RemoteSend.name in src.requests)
            assertTrue(src.requests.none { it in setOf("execution.remote.call", "execution.snapshot") })
            src.manager.call(ExecutionOperations.Revoke, ExecutionRef("link"))
            receiving.until { events -> events.any { it is HarnessEvent.Lost } }
            assertEquals(1, receiving.lane().filterIsInstance<HarnessEvent.Lost>().size)
        } finally { src.releaseView.complete(Unit); session.close(); scope.cancel(); src.close() }
    }
}
