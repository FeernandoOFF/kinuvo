package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.ByteWriteChannel
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.runtime.ViewUpdate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.readString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** A Server whose view sends what the test pushes and whose credential stays valid until [revoke]. */
private class ScriptedRuntime : OperationRuntime {
    private val invalid = CompletableDeferred<Unit>()
    private val updates = Channel<ViewUpdate>(Channel.UNLIMITED)
    private var revision = 0L
    var watching = false
    var viewOpen = false
    override val epoch = "e1"
    override val catalog get() = Catalog.descriptors
    override suspend fun capabilities(credential: Credential) = setOf(Capability.Device)
    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential) = Outcome.Failed(WireError(WireErrorCode.NotFound, operation))
    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> {
        viewOpen = true
        return Outcome.Ok(updates.receiveAsFlow().onCompletion { viewOpen = false })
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
    Streams(runtime, backgroundScope, limits) { "stream" }

/** A channel whose flushes hang once [stalled], like a client that stopped reading with the socket buffer full. */
private class Stallable(val inner: ByteChannel = ByteChannel()) : ByteWriteChannel by inner {
    var stalled = false
    override suspend fun flush() = if (stalled) awaitCancellation() else inner.flush()
}

/** Writes [connection] into a fresh channel until it ends; [text] closes the channel and reads what was written. */
private class Written(scope: CoroutineScope, connection: Connection) {
    val channel = Stallable()
    val out = channel.inner
    val job = scope.launch { connection.write(channel, "e1", 1.days) }
    suspend fun text(): String = coroutineScope {
        val reading = async { out.readRemaining().readString() }
        out.flushAndClose()
        reading.await()
    }
}

private fun String.count(event: String) = lineSequence().count { it == "event: $event" }

val StreamsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("revocation during a replay stops it, even while the client reads slowly", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val runtime = ScriptedRuntime()
            val streams = streams(runtime, StreamLimits(buffer = 100, heartbeat = 1.days))
            val first = streams.attach(credential, views, null)
            runtime.push(50, LARGE)
            runCurrent()
            streams.detach(first)
            val resumed = streams.attach(credential, views, StreamPosition("stream", 0))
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
            val connection = streams.attach(credential, views, null)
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
            val written = Written(backgroundScope, streams.attach(credential, views, null))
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
            val connection = streams.attach(credential, views, null)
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
            val written = Written(backgroundScope, streams.attach(credential, views, null))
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
