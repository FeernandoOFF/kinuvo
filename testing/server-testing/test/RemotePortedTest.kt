package kinuvo.testing.server

import kinuvo.protocol.runtime.Outcome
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
import kinuvo.protocol.device.DeviceOperations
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

private class Source(val server: TestServer, val directory: java.io.File, val hold: CompletableDeferred<Unit>, val snapshots: SnapshotGate) : AutoCloseable {
    private val gatewayScope = CoroutineScope(SupervisorJob() + server.harness.sources.dispatchers.default)
    lateinit var runtime: ServerRuntime
    lateinit var listener: NetworkListener
    lateinit var manager: KinuvoClient
    lateinit var url: String
    val sends = CopyOnWriteArrayList<String?>()
    lateinit var token: String
    val auth = DeviceAuth { testNow() }

    suspend fun start() {
        val links = RemoteLinks({ server.harness.sources.clock.now().toEpochMilliseconds() })
        val table = serverRoutes()
        val gate = snapshots
        val routes = object : Routes by table {
            override suspend fun dispatch(call: Call, operation: String, params: JsonElement): Outcome<JsonElement> {
                if (operation == ExecutionOperations.CallRemote.name) {
                    val input = ProtocolJson.decodeFromJsonElement(ExecutionOperations.CallRemote.params, params)
                    if (input.action == "send") sends += input.text
                    if (input.action == "snapshot") gate.before()
                    val response = table.dispatch(call, operation, params)
                    if (input.action == "snapshot") gate.after()
                    return response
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

/** Holds a snapshot answer back, after it was read, until released. */
private class SnapshotGate {
    @Volatile var holdNext: CompletableDeferred<Unit>? = null
    val held = CompletableDeferred<Unit>()
    @Volatile var pause: CompletableDeferred<Unit>? = null
    val calls = AtomicInteger()
    suspend fun before() { calls.incrementAndGet(); pause?.await() }
    suspend fun after() { val gate = holdNext ?: return; holdNext = null; held.complete(Unit); gate.await() }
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
    val binding = SessionBinding.of(SessionId("receiving"), sink, laneSink ?: HarnessSink { synchronized(lane) { lane += it } }, { _, _ -> }, scope)
    fun lane() = synchronized(lane) { lane.toList() }
    fun events() = synchronized(events) { events.toList() }
    suspend fun until(condition: (List<HarnessEvent>) -> Boolean) = withTimeout(10_000) { while (!condition(lane())) delay(10) }
}

private suspend fun Source.finished(session: SessionId, runs: Int) = withTimeout(10_000) {
    while (manager.call(SessionOperations.History, HistoryParams(AgentId("src"), session, 100)).count { it.entry is SessionEntry.RunEnded } < runs) delay(20)
}

private suspend fun source(script: kinuvo.testing.harness.ModelScript.() -> Unit = {}): Source {
    val hold = CompletableDeferred<Unit>()
    val server = TestServer.start(script = script, scenario = { agent("src") { it.copy(approvals = "full") } })
    return Source(server, Files.createTempDirectory("remote-ported").toFile(), hold, SnapshotGate()).also { it.start() }
}

private suspend fun Source.open(receiving: Receiving): ExecutionSession {
    val factory = RemoteExecutionFactory(SdkRemote({ SaveRemoteLink("source", url, token) }, "receiver"))
    return factory.open(HarnessConnection("remote", "Remote", ExecutionConnection.Remote("source")), AgentRegistration(AgentId("alias"), "Alias", "remote", remoteAgentId = "src"), receiving.binding)
}

val RemotePortedTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a dispatched turn reports under the requested id from start to terminal") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hello", runId = RunId("r1")), SteeringSource.None)
            receiving.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            delay(300)
            val lane = receiving.lane()
            assertEquals(HarnessEvent.TurnStarted(RunId("r1")), lane.first())
            assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed)), lane.filterIsInstance<HarnessEvent.TurnTerminal>())
            assertTrue(lane.filterIsInstance<HarnessEvent.Output>().all { it.runId == RunId("r1") })
            assertTrue(lane.filterIsInstance<HarnessEvent.Commit>().all { it.runId == RunId("r1") })
            assertEquals(RunId("r1"), receiving.events().filterIsInstance<AgentEvent.RunFinished>().single().runId)
            assertTrue(lane.last() is HarnessEvent.TurnTerminal)
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("a turn the source starts itself gets one minted id from its start to its terminal") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            val sessionId = SessionId(receiving.binding.state.snapshot().externalSessionId!!)
            src.manager.call(ChatOperations.Send, SendParams(AgentId("src"), sessionId, "hello"))
            receiving.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            val lane = receiving.lane()
            assertEquals(HarnessEvent.TurnStarted(null), lane.first())
            assertEquals(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running), (lane[1] as HarnessEvent.Output).event)
            val id = lane.filterIsInstance<HarnessEvent.TurnTerminal>().single().runId
            assertTrue(id.value.startsWith("remote:"))
            assertTrue(lane.filterIsInstance<HarnessEvent.Output>().all { it.runId == id })
            assertEquals(id, receiving.events().filterIsInstance<AgentEvent.RunFinished>().single().runId)
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("a submit that finds a turn in flight is rejected without sending") {
        val src = source()
        val gate = CompletableDeferred<Unit>()
        src.server.script.on("hold") { reply("done", after = gate) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hold", runId = RunId("a")), SteeringSource.None)
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("again", runId = RunId("b")), SteeringSource.None) }
            gate.complete(Unit)
            receiving.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            delay(300)
            val lane = receiving.lane()
            assertEquals(listOf(RunId("a")), lane.filterIsInstance<HarnessEvent.TurnTerminal>().map { it.runId })
            assertTrue(lane.none { it is HarnessEvent.TurnStarted && it.runId == RunId("b") })
            assertEquals(listOf<String?>("hold"), src.sends.toList())
        } finally { gate.complete(Unit); session.close(); scope.cancel(); src.close() }
    }

    test("a source that revokes access is reported lost once and ends no run") {
        val src = source()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            src.manager.call(ExecutionOperations.Revoke, ExecutionRef("link"))
            receiving.until { events -> events.any { it is HarnessEvent.Lost } }
            delay(500)
            val lane = receiving.lane()
            assertEquals(1, lane.count { it is HarnessEvent.Lost })
            assertTrue(lane.none { it is HarnessEvent.TurnTerminal })
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("a loss still reaches the lane when the sink throws handling it") {
        val src = source()
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> uncaught += e })
        val receiving = Receiving(scope)
        receiving.failOn = { if (it is AgentEvent.ExecutionPhaseChanged && it.phase == ExecutionPhase.Lost) IllegalStateException("sink failed") else null }
        val session = src.open(receiving)
        try {
            src.manager.call(ExecutionOperations.Revoke, ExecutionRef("link"))
            receiving.until { events -> events.any { it is HarnessEvent.Lost } }
            delay(300)
            assertEquals(1, receiving.lane().count { it is HarnessEvent.Lost })
            assertEquals(emptyList(), uncaught.toList())
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("a snapshot read before a send can't end the new run early") {
        val src = source { on("one") { reply("first") }; on("two") { reply("second") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("one", runId = RunId("a")), SteeringSource.None)
            receiving.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            delay(400)
            val release = CompletableDeferred<Unit>()
            src.snapshots.holdNext = release
            withTimeout(10_000) { src.snapshots.held.await() }
            session.submit(ExecutionInput("two", runId = RunId("b")), SteeringSource.None)
            release.complete(Unit)
            receiving.until { events -> events.count { it is HarnessEvent.TurnTerminal } == 2 }
            val lane = receiving.lane()
            assertEquals(listOf(RunId("a"), RunId("b")), lane.filterIsInstance<HarnessEvent.TurnTerminal>().map { it.runId })
            val start = lane.indexOfFirst { it is HarnessEvent.TurnStarted && it.runId == RunId("b") }
            assertTrue(start > lane.indexOfFirst { it is HarnessEvent.TurnTerminal && it.runId == RunId("a") })
            val end = lane.indexOfFirst { it is HarnessEvent.TurnTerminal && it.runId == RunId("b") }
            assertTrue(lane.take(end).any { it is HarnessEvent.Commit && it.runId == RunId("b") })
            assertEquals(2, lane.count { it is HarnessEvent.TurnStarted })
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("a cancelled turn ends once as cancelled") {
        val gate = CompletableDeferred<Unit>()
        val src = source { on("slow") { reply("late", after = gate) } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("slow", runId = RunId("a")), SteeringSource.None)
            delay(300)
            session.cancel()
            receiving.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            delay(400)
            assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("a"), RunEndOutcome.Cancelled)), receiving.lane().filterIsInstance<HarnessEvent.TurnTerminal>())
        } finally { gate.complete(Unit); session.close(); scope.cancel(); src.close() }
    }

    test("an idle publish that fails after the terminal doesn't end the turn twice") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        var failed = false
        receiving.failOn = { if (it is AgentEvent.ExecutionPhaseChanged && it.phase == ExecutionPhase.Idle && !failed) { failed = true; IllegalStateException("idle failed") } else null }
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hello", runId = RunId("a")), SteeringSource.None)
            receiving.until { events -> events.any { it is HarnessEvent.Lost } }
            delay(300)
            val lane = receiving.lane()
            assertEquals(1, lane.count { it is HarnessEvent.TurnTerminal })
            assertEquals(1, lane.count { it is HarnessEvent.Lost })
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("a sink that cancels itself while ending the run retires the binding as lost") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        receiving.failOn = { if (it is AgentEvent.RunFinished) CancellationException("sink") else null }
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hello", runId = RunId("a")), SteeringSource.None)
            receiving.until { events -> events.any { it is HarnessEvent.Lost } }
            delay(300)
            val lane = receiving.lane()
            assertEquals(HarnessEvent.TurnStarted(RunId("a")), lane.first())
            assertEquals(1, lane.count { it is HarnessEvent.Lost })
            assertTrue(lane.none { it is HarnessEvent.TurnTerminal })
            val failure = assertFails { session.submit(ExecutionInput("again", runId = RunId("b")), SteeringSource.None) }
            assertFalse(failure is ExecutionRejected)
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("cancelling the binding's scope without closing closes the client and the lane") {
        val src = source { on("hello") { reply("hi there") } }
        val executor = Executors.newSingleThreadExecutor()
        val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        val receiving = Receiving(scope)
        val changes = AtomicInteger()
        val release = CountDownLatch(1)
        val watcher = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) { src.manager.events(DeviceOperations.DevicesChanged).collect { changes.incrementAndGet() } }
        try {
            executor.execute { release.await() }
            src.open(receiving)
            withTimeout(10_000) { while (changes.get() < 1) delay(10) }
            val connected = changes.get()
            scope.cancel()
            release.countDown()
            withTimeout(10_000) { while (changes.get() == connected) delay(10) }
            val after = src.snapshots.calls.get()
            delay(600)
            assertEquals(after, src.snapshots.calls.get())
        } finally { release.countDown(); watcher.cancel(); executor.shutdownNow(); src.close() }
    }

    test("a submit queued behind a failing sink sees the binding retired") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val reached = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        receiving.failOn = { if (it is AgentEvent.RunFinished) { reached.complete(Unit); gate.await(); CancellationException("sink") } else null }
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hello", runId = RunId("a")), SteeringSource.None)
            withTimeout(10_000) { reached.await() }
            val again = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.submit(ExecutionInput("again", runId = RunId("b")), SteeringSource.None) }.exceptionOrNull() }
            gate.complete(Unit)
            val failure = withTimeout(10_000) { again.await() }
            assertTrue(failure is IllegalStateException && failure !is ExecutionRejected && failure.message == "The source connection is lost", "was $failure")
            receiving.until { events -> events.any { it is HarnessEvent.Lost } }
            assertEquals(listOf<String?>("hello"), src.sends.toList())
        } finally { gate.complete(Unit); session.close(); scope.cancel(); src.close() }
    }

    test("a sink that blocks on the loss can't hold the session open") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val blocked = CompletableDeferred<Unit>()
        receiving.failOn = { if (it is AgentEvent.RunFinished) CancellationException("sink") else null }
        receiving.blockOn = { (it is AgentEvent.ExecutionPhaseChanged && it.phase == ExecutionPhase.Lost).also { match -> if (match) blocked.complete(Unit) } }
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hello", runId = RunId("a")), SteeringSource.None)
            withTimeout(10_000) { blocked.await() }
            withTimeout(10_000) { session.close() }
        } finally { scope.cancel(); src.close() }
    }

    test("a timeout raised inside the sink retires the binding instead of reading as a slow snapshot") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val timeout = runBlocking { try { withTimeout(1) { delay(100) }; null } catch (e: TimeoutCancellationException) { e } }
        receiving.failOn = { if (it is AgentEvent.RunFinished) timeout else null }
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hello", runId = RunId("a")), SteeringSource.None)
            receiving.until { events -> events.any { it is HarnessEvent.Lost } }
            assertTrue(receiving.lane().none { it is HarnessEvent.TurnTerminal })
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("a turn that completed between polls publishes Running before its first output") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val session = src.open(receiving)
        try {
            val sessionId = SessionId(receiving.binding.state.snapshot().externalSessionId!!)
            val pause = CompletableDeferred<Unit>()
            src.snapshots.pause = pause
            delay(400)
            src.manager.call(ChatOperations.Send, SendParams(AgentId("src"), sessionId, "hello"))
            src.finished(sessionId, 1)
            pause.complete(Unit)
            receiving.until { events -> events.any { it is HarnessEvent.TurnTerminal } }
            delay(300)
            val lane = receiving.lane()
            assertEquals(HarnessEvent.TurnStarted(null), lane[0])
            assertEquals(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running), (lane[1] as HarnessEvent.Output).event)
            assertTrue(lane.indexOfFirst { it is HarnessEvent.Commit } > 1)
            val events = receiving.events()
            assertTrue(events.indexOfFirst { it is AgentEvent.ExecutionPhaseChanged && it.phase == ExecutionPhase.Running } in 0 until events.indexOfFirst { it is AgentEvent.RunFinished })
            val running = synchronized(receiving.committed) { receiving.committed.size }
            assertTrue(running > 0)
        } finally { session.close(); scope.cancel(); src.close() }
    }

    test("the ported path publishes what the legacy path does, apart from run ids") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val receiving = Receiving(scope)
        val legacySink = Receiving(scope)
        val legacyState = ExecutionState(SessionId("legacy"), sink = legacySink.sink)
        val factory = RemoteExecutionFactory(SdkRemote({ SaveRemoteLink("source", src.url, src.token) }, "receiver"))
        val config = HarnessConnection("remote", "Remote", ExecutionConnection.Remote("source"))
        val registration = AgentRegistration(AgentId("alias"), "Alias", "remote", remoteAgentId = "src")
        val legacy = factory.open(config, registration, legacyState, ExecutionBroker(legacyState), scope)
        val ported = src.open(receiving)
        suspend fun betweenPolls(session: suspend () -> SessionId, send: suspend () -> Unit) {
            val pause = CompletableDeferred<Unit>()
            src.snapshots.pause = pause
            delay(400)
            send()
            src.finished(session(), 1)
            src.snapshots.pause = null
            pause.complete(Unit)
        }
        try {
            betweenPolls({ SessionId(legacyState.snapshot().externalSessionId!!) }) { legacy.prompt(ExecutionInput("hello")) }
            withTimeout(10_000) { while (legacySink.events().none { it is AgentEvent.RunFinished }) delay(10) }
            betweenPolls({ SessionId(receiving.binding.state.snapshot().externalSessionId!!) }) { ported.submit(ExecutionInput("hello", runId = RunId("run-under-test")), SteeringSource.None) }
            withTimeout(10_000) { while (receiving.events().none { it is AgentEvent.RunFinished }) delay(10) }
            delay(400)
            fun normal(value: Any, generation: String, run: String?) = value.toString().replace(generation, "G").replace(Regex("remote:G:[0-9a-f-]{36}"), "RUN")
                .let { text -> run?.let { text.replace(it, "RUN") } ?: text }.replace(Regex("writtenAt=\\d+"), "T").replace(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "U")
            assertEquals(legacySink.events().map { normal(it, legacyState.generation, null) }, receiving.events().map { normal(it, receiving.binding.state.generation, "run-under-test") })
            val legacyEntries = synchronized(legacySink.committed) { legacySink.committed.map { normal(it, legacyState.generation, null) } }
            val portedEntries = synchronized(receiving.committed) { receiving.committed.map { normal(it, receiving.binding.state.generation, "run-under-test") } }
            assertEquals(legacyEntries, portedEntries)
        } finally { legacy.close(); ported.close(); scope.cancel(); src.close() }
    }

    test("closing the session stops a lane that never returns") {
        val src = source { on("hello") { reply("hi there") } }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reached = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val receiving = Receiving(scope, HarnessSink { reached.complete(Unit); try { awaitCancellation() } finally { released.complete(Unit) } })
        val session = src.open(receiving)
        try {
            session.submit(ExecutionInput("hello", runId = RunId("a")), SteeringSource.None)
            withTimeout(10_000) { reached.await() }
            session.close()
            withTimeout(10_000) { released.await() }
        } finally { scope.cancel(); src.close() }
    }
}
