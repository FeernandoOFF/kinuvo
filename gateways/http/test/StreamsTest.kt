package kinuvo.gateways.http

import kinuvo.protocol.screen.ScreenOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.ByteWriteChannel
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunAgentInput
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.runtime.GatewayLimits
import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionUpdate
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.readString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A Server whose view sends what the test pushes and whose credential stays valid until [revoke]. */
private class ScriptedRuntime : OperationRuntime {
    private val invalid = CompletableDeferred<Unit>()
    private val updates = Channel<ViewUpdate>(Channel.UNLIMITED)
    private var revision = 0L
    var watching = false
    var viewOpen = false
    var attached = 0
    private val events = Channel<ServerEvent>(Channel.UNLIMITED)
    private var listening = false

    /** Publishes [event] as a Server does: only listeners already open receive it. */
    fun publish(event: ServerEvent) { if (listening) events.trySend(event) }

    fun failEvents() = events.close(IllegalStateException("fell behind"))
    override val epoch = "e1"
    override val catalog get() = Catalog.descriptors
    override suspend fun capabilities(credential: Credential) = setOf(Capability.Device)
    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential) = Outcome.Failed(WireError(WireErrorCode.NotFound, operation))
    var openOverride: ((JsonElement) -> Flow<ViewUpdate>)? = null
    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> {
        openOverride?.let { return Outcome.Ok(it(params)) }
        viewOpen = true
        return Outcome.Ok(updates.receiveAsFlow().onCompletion { viewOpen = false })
    }
    override suspend fun events(names: Set<String>, credential: Credential, stream: String): Outcome<Flow<ServerEvent>> {
        listening = true
        return Outcome.Ok(events.receiveAsFlow())
    }
    override suspend fun attach(credential: Credential, stream: String): Attachment {
        attached++
        return Attachment { attached-- }
    }
    override suspend fun awaitInvalid(credential: Credential) {
        watching = true
        try { invalid.await() } finally { watching = false }
    }

    fun revoke() = invalid.complete(Unit)

    /** Pushes the snapshot, then [count] deltas of [size] characters each. */
    fun push(count: Int, size: Int = 8) {
        if (revision == 0L) updates.trySend(ViewUpdate.Snapshot(0, JsonPrimitive("snapshot")))
        repeat(count) { updates.trySend(ViewUpdate.Delta(revision, ++revision, JsonPrimitive("x".repeat(size)))) }
    }
}

private val credential = Credential("token")
private val views = listOf(ViewRequest("v", "sessions.view"))
private const val LARGE = 64 * 1024

private fun TestScope.streams(runtime: ScriptedRuntime, limits: StreamLimits = StreamLimits(heartbeat = 1.days)) =
    Streams(runtime, backgroundScope, limits, { "stream" }, runtime.limits)

/** A channel whose flushes hang once [stalled], like a client that stopped reading with the socket buffer full. */
private class Stallable(val inner: ByteChannel = ByteChannel()) : ByteWriteChannel by inner {
    var stalled = false
    override suspend fun flush() = if (stalled) awaitCancellation() else inner.flush()
}

/** Writes [connection] into a fresh channel until it ends; [text] closes the channel and reads what was written. */
private class Written(scope: CoroutineScope, connection: Connection, heartbeat: Duration = 1.days) {
    val channel = Stallable()
    val out = channel.inner
    val job = scope.launch { connection.write(channel, "e1", heartbeat) }
    suspend fun text(): String = coroutineScope {
        val reading = async { out.readRemaining().readString() }
        out.flushAndClose()
        reading.await()
    }
}

private fun String.count(event: String) = lineSequence().count { it == "event: $event" }

val StreamsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("an owner can explicitly close its attached predecessor without closing another instance", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            var next = 0
            val streams = Streams(runtime, backgroundScope, StreamLimits(), { "stream-${++next}" }, runtime.limits)
            val first = assertNotNull(streams.attach(credential, emptyList(), null))
            val other = assertNotNull(streams.attach(credential, emptyList(), null))
            assertFailsWith<AttachedStream> { streams.attach(credential, emptyList(), null, replace = first.stream.id) }
            assertFailsWith<AttachedStream> { streams.attach(credential, emptyList(), StreamPosition(first.stream.id, 1)) }
            assertFalse(streams.close(Credential("other"), first.stream.id))
            assertFalse(first.ended.isCompleted)
            assertFalse(other.ended.isCompleted)
            assertTrue(streams.close(credential, first.stream.id))
            assertTrue(first.ended.isCompleted)
            assertNull(streams[first.stream.id])
            assertFalse(other.ended.isCompleted)
            assertEquals(other.stream, streams[other.stream.id])
            assertNotNull(streams.attach(credential, emptyList(), null))
        }
    }

    test("an event arriving at the heartbeat deadline is delivered", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val connection = assertNotNull(streams(ScriptedRuntime()).attach(credential, emptyList(), null))
            backgroundScope.launch {
                delay(100.milliseconds)
                connection.live.send(Sent(1, StreamEvents.Event, "devices.changed"))
            }
            val written = Written(backgroundScope, connection, 100.milliseconds)
            runCurrent()
            advanceTimeBy(100.milliseconds)
            runCurrent()
            connection.end(null)
            runCurrent()
            assertEquals(1, written.text().count(StreamEvents.Event))
        }
    }

    test("AG-UI delivers a run event arriving at the heartbeat deadline", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val agent = AgentId("agent")
            val session = SessionId("session")
            val started = AgUiEvent.RunStarted(session.value, "run")
            val finished = AgUiEvent.RunFinished(session.value, "run")
            val updates = Channel<SessionUpdate>(Channel.UNLIMITED)
            backgroundScope.launch {
                delay(100.milliseconds)
                updates.send(SessionUpdate(agent, session, SessionChange.Run(started, "run", 0)))
                delay(1.milliseconds)
                updates.send(SessionUpdate(agent, session, SessionChange.Run(finished, "run", 1)))
                updates.close()
            }
            val run = AgUiRun(ScriptedRuntime(), credential, agent, session, "agui", RunAgentInput(session.value, "run"))
            val out = ByteChannel()
            val writer = backgroundScope.launch { run.write(AgUiPlan.Follow("run"), updates, out, 100.milliseconds, CompletableDeferred()) }
            runCurrent()
            advanceTimeBy(101.milliseconds)
            runCurrent()
            assertTrue(writer.isCompleted)
            out.flushAndClose()
            val events = out.readRemaining().readString().lineSequence().filter { it.startsWith("data: ") }
                .map { ProtocolJson.decodeFromString(AgUiEvent.serializer(), it.removePrefix("data: ")) }.toList()
            assertEquals(listOf(started, finished), events)
        }
    }

    test("slow replacement cleanup is bounded and does not block another credential's fresh opens or resumes", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val closing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runtime = object : OperationRuntime by ScriptedRuntime() {
                override suspend fun events(names: Set<String>, credential: Credential, stream: String): Outcome<Flow<ServerEvent>> = Outcome.Ok(flow {
                    try { awaitCancellation() }
                    finally { if (stream == "stream-1") withContext(NonCancellable) { closing.complete(Unit); release.await() } }
                })
            }
            var next = 0
            val streams = Streams(runtime, backgroundScope, StreamLimits(replacementTimeout = 5.seconds), { "stream-${++next}" }, runtime.limits)
            val a = assertNotNull(streams.attach(credential, emptyList(), null))
            runCurrent()
            streams.detach(a)
            val replacement = async { streams.attach(credential, emptyList(), null, replace = a.stream.id) }
            try {
                closing.await()
                assertFalse(replacement.isCompleted)
                assertNull(streams.attach(credential, emptyList(), StreamPosition(a.stream.id, 0)), "a reserved predecessor cannot resume")
                val other = Credential("other")
                val opening = async { streams.attach(other, emptyList(), null) }
                runCurrent()
                assertTrue(opening.isCompleted, "another credential opens before cleanup finishes")
                val b = assertNotNull(opening.await())
                streams.detach(b)
                val resuming = async { streams.attach(other, emptyList(), StreamPosition(b.stream.id, 0)) }
                runCurrent()
                assertTrue(resuming.isCompleted, "another credential resumes before cleanup finishes")
                assertTrue(assertNotNull(resuming.await()).resumed)
                assertFalse(replacement.isCompleted)
                advanceTimeBy(5.seconds)
                runCurrent()
                assertNull(replacement.await(), "the deadline refuses the opening instead of holding a permit indefinitely")
                assertNotNull(streams[a.stream.id], "unfinished cleanup still counts against retention")
                release.complete(Unit)
                runCurrent()
                assertNull(streams[a.stream.id])
                assertNotNull(streams.attach(credential, emptyList(), null, replace = a.stream.id), "retry succeeds after cleanup")
            } finally { release.complete(Unit) }
        }
    }

    test("attachment cleanup keeps the stream identity and budget after replacement times out", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val closing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runtime = object : OperationRuntime by ScriptedRuntime() {
                override suspend fun attach(credential: Credential, stream: String) = Attachment {
                    closing.complete(Unit)
                    release.await()
                }
            }
            var next = 0
            val streams = Streams(runtime, backgroundScope, StreamLimits(), { "stream-${++next}" },
                GatewayLimits(activeStreams = 1, activeStreamsPerCredential = 1, retainedStreams = 1, retainedStreamsPerCredential = 1))
            val first = assertNotNull(streams.attach(credential, emptyList(), null))
            runCurrent()
            streams.detach(first)
            closing.await()
            try {
                val replacement = async { streams.attach(credential, emptyList(), null, replace = first.stream.id) }
                runCurrent()
                advanceTimeBy(5.seconds)
                runCurrent()
                assertNull(replacement.await())
                assertNotNull(streams[first.stream.id], "attachment cleanup retains identity after event cleanup")
                assertNull(streams.attach(credential, emptyList(), null), "plain fresh opens still count the closing stream")
                assertNull(streams.attach(Credential("other"), emptyList(), null), "the global budget still counts the closing stream")
                val retry = async { streams.attach(credential, emptyList(), null, replace = first.stream.id) }
                runCurrent()
                assertFalse(retry.isCompleted)
                release.complete(Unit)
                runCurrent()
                assertNotNull(retry.await())
                assertNull(streams[first.stream.id])
            } finally { release.complete(Unit) }
        }
    }

    test("a stream holds presence while a connection is attached, and releases it on a drop or a close", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val first = assertNotNull(streams.attach(credential, views, null))
            assertEquals(1, runtime.attached)
            val second = assertNotNull(streams.attach(credential, views, StreamPosition("stream", 0)))
            assertEquals(1, runtime.attached, "a replacing connection keeps the one attachment")
            streams.detach(first)
            runCurrent()
            assertEquals(1, runtime.attached, "a replaced connection leaving doesn't release it")
            streams.detach(second)
            runCurrent()
            assertEquals(0, runtime.attached)
            assertNotNull(streams.attach(credential, views, StreamPosition("stream", 0)))
            assertEquals(1, runtime.attached)
            runtime.revoke()
            runCurrent()
            assertEquals(0, runtime.attached)
        }
    }

    test("an event published as soon as the opening is written reaches the connection", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val connection = assertNotNull(streams.attach(credential, emptyList(), null, setOf("devices.changed")))
            // Nothing has been dispatched yet: the listener must already be open once the connection exists.
            runtime.publish(ServerEvent("devices.changed", JsonPrimitive(1)))
            val written = Written(backgroundScope, connection)
            assertEquals("event: ${StreamEvents.Opened}", written.out.readUTF8Line())
            runCurrent()
            assertEquals(1, written.text().count(StreamEvents.Event))
        }
    }

    test("a resumed connection replays the stream's updates but never a Device call sent before the drop", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val first = assertNotNull(streams.attach(credential, emptyList(), null))
            streams.detach(first)
            runtime.publish(ServerEvent("session.update", JsonPrimitive(1)))
            runtime.publish(ServerEvent(StreamEvents.DeviceCall, JsonPrimitive("call")))
            runtime.publish(ServerEvent("session.update", JsonPrimitive(2)))
            runCurrent()
            val resumed = assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 0)))
            assertTrue(resumed.resumed)
            assertEquals(listOf(StreamEvents.Event, StreamEvents.Event), resumed.replay.map { it.event })
            assertEquals(listOf(1L, 3L), resumed.replay.map { it.sequence })
        }
    }

    test("a resumed connection never replays frames of a view it dropped", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val first = assertNotNull(streams.attach(credential, views, null))
            runCurrent()
            streams.detach(first)
            runtime.push(2)
            runCurrent()
            val resumed = assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 0)))
            assertTrue(resumed.replay.none { it.view == "v" })
            assertTrue(resumed.replay.none { it.event == StreamEvents.Snapshot || it.event == StreamEvents.Delta })
        }
    }

    test("a replaced view's cancelled collector can't add frames after its replacement", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            // A raw Flow, unlike flow {}, lets the cancelled collector emit, as a slow serializer would.
            runtime.openOverride = { params ->
                object : Flow<ViewUpdate> {
                    override suspend fun collect(collector: kotlinx.coroutines.flow.FlowCollector<ViewUpdate>) {
                        try { awaitCancellation() } finally {
                            if (params == JsonPrimitive("A")) withContext(NonCancellable) { collector.emit(ViewUpdate.Snapshot(0, JsonPrimitive("late-A"))) }
                        }
                    }
                }
            }
            val streams = streams(runtime)
            val first = assertNotNull(streams.attach(credential, listOf(ViewRequest("v", "sessions.view", JsonPrimitive("A"))), null))
            runCurrent()
            streams.detach(first)
            val second = assertNotNull(streams.attach(credential, listOf(ViewRequest("v", "sessions.view", JsonPrimitive("B"))), StreamPosition("stream", 0)))
            runCurrent()
            streams.detach(second)
            val third = assertNotNull(streams.attach(credential, listOf(ViewRequest("v", "sessions.view", JsonPrimitive("B"))), StreamPosition("stream", 0)))
            assertTrue(third.replay.none { "late-A" in it.data })
        }
    }

    test("a resumed connection replays only each screen subscription's latest frame", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val first = assertNotNull(streams.attach(credential, emptyList(), null))
            streams.detach(first)
            fun frame(subscription: String) = ServerEvent(ScreenOperations.ScreenFrame.name, JsonObject(mapOf("subscription" to JsonPrimitive(subscription))))
            listOf(frame("s1"), frame("s2"), ServerEvent("session.update", JsonPrimitive(1)), frame("s1")).forEach(runtime::publish)
            runCurrent()
            val resumed = assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 0)))
            assertEquals(listOf(2L, 3L, 4L), resumed.replay.map { it.sequence })
        }
    }

    test("a screen subscription's end replaces its frame in the replay buffer, so watch cycles retain nothing", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            streams.detach(assertNotNull(streams.attach(credential, emptyList(), null)))
            fun subscription(id: String) = JsonObject(mapOf("subscription" to JsonPrimitive(id), "image" to JsonPrimitive("x".repeat(LARGE))))
            repeat(100) { cycle ->
                runtime.publish(ServerEvent(ScreenOperations.ScreenFrame.name, subscription("s$cycle")))
                runtime.publish(ServerEvent(ScreenOperations.ScreenStatus.name, JsonObject(mapOf("subscription" to JsonPrimitive("s$cycle")))))
            }
            runCurrent()
            val resumed = assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 0)))
            assertTrue(resumed.replay.none { it.data.contains("\"${ScreenOperations.ScreenFrame.name}\"") }, "no ended subscription's frame is retained")
            assertEquals(100, resumed.replay.size)
        }
    }

    test("buffered screen frames are bounded in bytes; a connection that missed an evicted one starts a new stream", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime, StreamLimits(heartbeat = 1.days, screenBytes = 3L * LARGE))
            streams.detach(assertNotNull(streams.attach(credential, emptyList(), null)))
            fun frame(id: String) = ServerEvent(ScreenOperations.ScreenFrame.name, JsonObject(mapOf("subscription" to JsonPrimitive(id), "image" to JsonPrimitive("x".repeat(LARGE)))))
            runtime.publish(ServerEvent("session.update", JsonPrimitive(1)))
            (1..4).forEach { runtime.publish(frame("s$it")) }
            runCurrent()
            val resumed = assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 3)))
            assertTrue(resumed.resumed)
            assertEquals(listOf(4L, 5L), resumed.replay.map { it.sequence })
            assertTrue(resumed.replay.sumOf { it.data.encodeToByteArray().size.toLong() } <= 3L * LARGE)
            streams.detach(resumed)
            assertTrue(assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 0))).resumed.not(), "the first frame was evicted")
        }
    }

    test("a single oversized screen event is delivered live but cannot be replayed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime, StreamLimits(heartbeat = 1.days, screenBytes = 180))
            val connection = assertNotNull(streams.attach(credential, emptyList(), null))
            val status = JsonObject(mapOf("subscription" to JsonPrimitive("s1"), "message" to JsonPrimitive("é".repeat(60))))
            runtime.publish(ServerEvent(ScreenOperations.ScreenStatus.name, status))
            runCurrent()
            val sent = connection.live.receive()
            assertEquals(1L, sent.sequence)
            assertTrue(sent.data.length <= 180)
            assertTrue(sent.data.encodeToByteArray().size > 180)
            val resumed = assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 1)))
            assertTrue(resumed.resumed)
            assertTrue(resumed.replay.isEmpty())
            streams.detach(resumed)
            assertTrue(!assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 0))).resumed)
        }
    }

    test("events of the stream's families are buffered and replayed; a failing event flow ends the stream", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val family = setOf("devices.changed")
            val first = assertNotNull(streams.attach(credential, emptyList(), null, family))
            streams.detach(first)
            runtime.publish(ServerEvent("devices.changed", JsonPrimitive(1)))
            runCurrent()
            val resumed = assertNotNull(streams.attach(credential, emptyList(), StreamPosition("stream", 0), family))
            assertEquals(listOf(StreamEvents.Event), resumed.replay.map { it.event })
            assertTrue(resumed.resumed)
            runtime.failEvents()
            runCurrent()
            assertTrue(resumed.ended.isCompleted)
            assertNull(streams["stream"], "the client's next connection starts a new stream")
        }
    }

    test("revocation during a replay stops it, even while the client reads slowly", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime, StreamLimits(buffer = 100, heartbeat = 1.days))
            val first = assertNotNull(streams.attach(credential, views, null))
            runtime.push(50, LARGE)
            runCurrent()
            streams.detach(first)
            val resumed = assertNotNull(streams.attach(credential, views, StreamPosition("stream", 0)))
            assertEquals(51, resumed.replay.size)
            val written = Written(backgroundScope, resumed)
            runCurrent()
            assertEquals("event: ${StreamEvents.Opened}", written.out.readUTF8Line())
            runCurrent()
            runtime.revoke()
            advanceTimeBy(5.seconds)
            assertTrue(written.job.isCompleted)
            assertTrue(written.out.isClosedForWrite, "the stuck response was not aborted")
        }
    }

    test("revocation discards queued live events and ends a backed-up connection", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime, StreamLimits(buffer = 300, heartbeat = 1.days))
            val connection = assertNotNull(streams.attach(credential, views, null))
            val written = Written(backgroundScope, connection)
            runtime.push(200, LARGE)
            runCurrent()
            assertTrue(!written.job.isCompleted)
            runtime.revoke()
            advanceTimeBy(5.seconds)
            assertTrue(written.job.isCompleted)
            assertTrue(connection.live.isClosedForReceive)
            assertTrue(written.out.isClosedForWrite, "the stuck response was not aborted")
            assertNull(streams["stream"])
        }
    }

    test("revocation of an idle connection tells it why and ends it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val written = Written(backgroundScope, assertNotNull(streams.attach(credential, views, null)))
            runtime.push(2)
            runCurrent()
            runtime.revoke()
            runCurrent()
            assertTrue(written.job.isCompleted)
            val text = written.text()
            assertEquals(1, text.count(StreamEvents.Snapshot))
            assertEquals(2, text.count(StreamEvents.Delta))
            assertTrue(text.trimEnd().lines().takeLast(2).first() == "event: ${StreamEvents.Closed}", text)
            assertTrue(!runtime.viewOpen && !runtime.watching)
        }
    }

    test("a connection whose send queue overflows ends, and its stream expires after the retention", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime, StreamLimits(buffer = 2, retention = 60.seconds, heartbeat = 1.days))
            val connection = assertNotNull(streams.attach(credential, views, null))
            runtime.push(3)
            runCurrent()
            assertTrue(connection.ended.isCompleted && connection.live.isClosedForReceive)
            assertTrue(streams["stream"] != null && runtime.viewOpen && runtime.watching)
            advanceTimeBy(61.seconds)
            assertNull(streams["stream"])
            assertTrue(!runtime.viewOpen && !runtime.watching)
        }
    }

    test("a close event that hits backpressure aborts the response after the grace", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime)
            val written = Written(backgroundScope, assertNotNull(streams.attach(credential, views, null)))
            runtime.push(1)
            runCurrent()
            written.channel.stalled = true
            runtime.revoke()
            runCurrent()
            assertTrue(!written.job.isCompleted)
            advanceTimeBy(2.seconds)
            assertTrue(written.job.isCompleted)
            assertTrue(written.out.isClosedForWrite)
            assertNull(streams["stream"])
        }
    }
}
