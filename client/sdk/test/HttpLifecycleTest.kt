@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package kinuvo.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.serializer
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kinuvo.protocol.voice.TranscribeParams
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.protocol.session.SessionId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private class HttpFixture(scope: TestScope, capacity: Int = 256, backgroundScoped: Boolean = false) {
    val requests = Channel<HttpRequestData>(Channel.UNLIMITED)
    val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
    val http = HttpClient(MockEngine) {
        engine {
            dispatcher = StandardTestDispatcher(scope.testScheduler)
            addHandler {
                requests.send(it)
                val body = ByteChannel(autoFlush = true)
                bodies.send(body)
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
        install(HttpRequestRetry) { retryOnServerErrors(maxRetries = 5) }
    }
    val transport = HttpTransport("https://example.test", "first", http, queueCapacity = capacity, reconnectDelay = { 1.seconds }, backgroundScoped = backgroundScoped)
    suspend fun open(id: String = "s", epoch: String = "e", resumed: Boolean = false): ByteChannel {
        val body = bodies.receive()
        body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"$id\",\"epoch\":\"$epoch\",\"resumed\":$resumed}\n\n")
        return body
    }
    suspend fun event(body: ByteChannel, id: Int) = body.writeStringUtf8("event: kinuvo:event\nid: s:$id\ndata: {\"name\":\"devices.changed\",\"payload\":$id}\n\n")
    suspend fun close() { transport.dispose(); http.close() }
}

private object HttpTestOperations : OperationFamily<DeviceError>(DeviceError, 1) {
    val Keyed = command("test.keyed", Unit.serializer(), Unit.serializer(), Retry.Keyed)
}

val HttpLifecycleTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("event families and consumer acceptance govern replay") {
        with(testScope) {
            val f = HttpFixture(this)
            try {
                f.transport.eventFamilies(setOf("devices.changed"))
                val accepted = mutableListOf<String>()
                val second = CompletableDeferred<Unit>()
                var stream = async { f.transport.connect(onEvent = { if (accepted.size == 1) second.await(); accepted += it.name }) }
                var body = f.open()
                f.event(body, 1); runCurrent()
                f.event(body, 2); runCurrent()
                assertEquals(listOf("devices.changed"), accepted)
                stream.cancelAndJoin()
                assertTrue(f.requests.receive().url.parameters["events"]!!.contains("devices.changed"))
                stream = async { f.transport.connect(onEvent = { accepted += it.name }) }
                body = f.open(resumed = true); runCurrent()
                assertEquals("s:1", f.requests.receive().headers[HttpHeaders.LastEventID])
                f.event(body, 2); runCurrent()
                assertEquals(2, accepted.size)
                stream.cancelAndJoin()
            } finally { f.close() }
        }
    }

    test("one instance has one connection owner and cancellation releases it") {
        with(testScope) {
            val f = HttpFixture(this)
            try {
                val first = async { f.transport.connect() }
                f.open(); runCurrent()
                assertFailsWith<IllegalStateException> { f.transport.connect() }
                assertFailsWith<IllegalStateException> { f.transport.run() }
                first.cancelAndJoin()
                val next = async { f.transport.connect() }
                f.open(); runCurrent()
                next.cancelAndJoin()
                assertNull(f.transport.connectedStream.value)
            } finally { f.close() }
        }
    }

    test("overflow resets the cursor rather than skipping events") {
        with(testScope) {
            val f = HttpFixture(this, capacity = 1)
            try {
                val first = async { f.transport.connect(onEvent = { awaitCancellation() }) }
                val body = f.open(); runCurrent()
                f.event(body, 1); runCurrent()
                f.event(body, 2); runCurrent()
                f.event(body, 3); runCurrent()
                assertEquals(StreamEnd.Overflow, first.await())
                f.requests.receive()
                val next = async { f.transport.connect() }
                f.open("fresh"); runCurrent()
                assertNull(f.requests.receive().headers[HttpHeaders.LastEventID])
                assertEquals(StreamReset.Overflow, f.transport.opening.value?.reason)
                next.cancelAndJoin()
            } finally { f.close() }
        }
    }

    test("silent half open stream times out but comments and partial bytes keep it alive") {
        with(testScope) {
            val f = HttpFixture(this)
            try {
                var stream = async { f.transport.connect() }
                f.open(); runCurrent()
                advanceTimeBy(30_001); runCurrent()
                assertEquals(StreamEnd.Idle, stream.await())
                stream = async { f.transport.connect() }
                val body = f.open(); runCurrent()
                repeat(5) {
                    advanceTimeBy(20_000)
                    body.writeStringUtf8(": heartbeat\n\n"); runCurrent()
                    assertFalse(stream.isCompleted)
                }
                repeat(3) {
                    advanceTimeBy(20_000)
                    body.writeStringUtf8(":"); runCurrent()
                    assertFalse(stream.isCompleted)
                }
                stream.cancelAndJoin()
            } finally { f.close() }
        }
    }

    test("background closes and resume opens afresh while a lease retains the existing connection") {
        with(testScope) {
            val f = HttpFixture(this)
            try {
                val owner = launch { f.transport.run() }
                val body = f.open(); runCurrent()
                val lease = f.transport.acquireConnectionLease(); runCurrent()
                f.transport.setActive(false); runCurrent()
                assertEquals("s", f.transport.connectedStream.value)
                assertFalse(body.isClosedForWrite)
                lease.close(); lease.close(); runCurrent()
                assertNull(f.transport.connectedStream.value)
                f.transport.setActive(true); runCurrent()
                f.open("resumed"); runCurrent()
                assertEquals(StreamReset.Background, f.transport.opening.value?.reason)
                f.transport.dispose()
                assertTrue(owner.isCompleted)
                assertFailsWith<IllegalStateException> { f.transport.connect() }
            } finally { f.close() }
        }
    }

    test("watch ids survive reconnect and releasing a watch never reuses its id") {
        with(testScope) {
            val f = HttpFixture(this)
            try {
                val a = f.transport.watch(SessionOperations.Sessions, SessionListParams(AgentId("a")), SessionPage::apply)
                val b = f.transport.watch(SessionOperations.Sessions, SessionListParams(AgentId("b")), SessionPage::apply)
                val owner = launch { f.transport.run() }
                f.open(); runCurrent()
                a.close(); runCurrent()
                f.open(resumed = true); runCurrent()
                f.requests.receive()
                val watches = f.requests.receive().url.parameters["views"]!!
                assertFalse(watches.contains("\"id\":\"${a.id}\""))
                assertTrue(watches.contains("\"id\":\"${b.id}\""))
                val c = f.transport.watch(SessionOperations.Sessions, SessionListParams(AgentId("c")), SessionPage::apply)
                assertTrue(c.id != b.id && c.id != a.id)
                owner.cancelAndJoin()
            } finally { f.close() }
        }
    }

    test("epoch changes are exposed and credentials force a new stream") {
        with(testScope) {
            val f = HttpFixture(this)
            try {
                var stream = async { f.transport.connect() }
                f.open(); runCurrent()
                stream.cancelAndJoin(); f.requests.receive()
                stream = async { f.transport.connect() }
                f.open("new", "epoch2"); runCurrent()
                assertEquals(StreamReset.Epoch, f.transport.opening.value?.reason)
                stream.cancelAndJoin(); f.requests.receive()
                f.transport.replaceCredential("replacement")
                stream = async { f.transport.connect() }
                f.open("third", "epoch2"); runCurrent()
                val request = f.requests.receive()
                assertEquals("Bearer replacement", request.headers[HttpHeaders.Authorization])
                assertNull(request.headers[HttpHeaders.LastEventID])
                assertEquals(StreamReset.Credential, f.transport.opening.value?.reason)
                stream.cancelAndJoin()
            } finally { f.close() }
        }
    }

    test("calls stay single attempt even when the supplied client retries") {
        with(testScope) {
            var calls = 0
            val http = HttpClient(MockEngine {
                calls++
                assertTrue(it.headers[StreamEvents.RequestHeader]!!.isNotEmpty())
                assertNull(it.headers["Idempotency-Key"])
                respond("{\"code\":\"unavailable\",\"message\":\"offline\"}", HttpStatusCode.ServiceUnavailable)
            }) { install(HttpRequestRetry) { retryOnServerErrors(maxRetries = 4) } }
            val transport = HttpTransport("https://example.test", "token", http)
            try {
                assertFailsWith<KinuvoException> { transport.call(SessionOperations.Create, AgentRef(AgentId("a"))) }
                assertEquals(1, calls)
                assertFailsWith<IllegalArgumentException> { transport.call(SessionOperations.Create, AgentRef(AgentId("a")), idempotencyKey = "bad") }
                assertEquals(1, calls)
            } finally { transport.dispose(); http.close() }
        }
    }
    test("keyed calls carry the caller key and request id with no automatic resend") {
        with(testScope) {
            var calls = 0
            val http = HttpClient(MockEngine {
                calls++
                assertEquals("submission", it.headers["Idempotency-Key"])
                assertEquals("request", it.headers[StreamEvents.RequestHeader])
                respond("{}", HttpStatusCode.OK)
            })
            val transport = HttpTransport("https://example.test", "token", http)
            try {
                transport.call(HttpTestOperations.Keyed, Unit, requestId = "request", idempotencyKey = "submission")
                assertEquals(1, calls)
            } finally { transport.dispose(); http.close() }
        }
    }

    test("background scoped clients stay connected without acquiring a lease") {
        with(testScope) {
            val f = HttpFixture(this, backgroundScoped = true)
            try {
                f.transport.setActive(false)
                val owner = launch { f.transport.run() }
                f.open(); runCurrent()
                assertEquals("s", f.transport.connectedStream.value)
                f.transport.setActive(true); runCurrent()
                assertTrue(f.bodies.tryReceive().isFailure)
                owner.cancelAndJoin()
            } finally { f.close() }
        }
    }

    test("one reconnect owner waits between failed attempts") {
        with(testScope) {
            var attempts = 0
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { attempts++; respond("offline", HttpStatusCode.ServiceUnavailable) }
                }
            }
            val transport = HttpTransport("https://example.test", "token", http, reconnectDelay = { (it + 1).seconds })
            try {
                val owner = launch { transport.run() }
                runCurrent(); assertEquals(1, attempts)
                advanceTimeBy(999); runCurrent(); assertEquals(1, attempts)
                advanceTimeBy(1); runCurrent(); assertEquals(2, attempts)
                advanceTimeBy(1999); runCurrent(); assertEquals(2, attempts)
                advanceTimeBy(1); runCurrent(); assertEquals(3, attempts)
                owner.cancelAndJoin()
            } finally { transport.dispose(); http.close() }
        }
    }

    test("explicit HTTP client bootstraps and keeps Computer on its own stream in the background") {
        with(testScope) {
            val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
            val requests = mutableListOf<HttpRequestData>()
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        requests += request
                        when (request.url.encodedPath) {
                            "/auth/device" -> respond(ProtocolJson.encodeToString(BootstrapResult.serializer(),
                                BootstrapResult("fresh", ConnectionDescription(operations = emptyList(), events = emptyList(), granted = emptySet(),
                                    serverName = "Fixture", capabilities = ServerCapabilities("fixture")))))
                            "/events" -> {
                                val body = ByteChannel(autoFlush = true)
                                bodies.send(body)
                                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                            }
                            else -> {
                                assertEquals("Bearer fresh", request.headers[HttpHeaders.Authorization])
                                assertEquals("s", request.headers[StreamEvents.StreamHeader])
                                respond("{}")
                            }
                        }
                    }
                }
            }
            val transport = HttpTransport("https://example.test", "initial", http)
            val client = KinuvoClient("wss://example.test/ws", "Device", token = "initial", transport = transport, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                val connecting = async { client.connect() }
                var body = bodies.receive()
                body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                assertEquals("fresh", connecting.await().token)
                client.setViewing(SessionId("session")); runCurrent()
                val lease = client.acquireConnectionLease()
                client.setActive(false); runCurrent()
                assertEquals("s", transport.connectedStream.value)
                assertEquals(false, client.foreground.value)
                val presence = requests.last { it.url.encodedPath == "/operations/client.presence" }.body
                assertTrue(presence.toString().contains("false"))
                assertFalse(presence.toString().contains("session"))
                lease.close(); runCurrent()
                assertNull(transport.connectedStream.value)
                client.setActive(true); runCurrent()
                body = bodies.receive()
                body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                runCurrent()
                assertEquals(StreamReset.Background, client.streamOpenings?.value?.reason)
            } finally { client.close(); transport.dispose(); http.close(); runCurrent() }
        }
    }

    test("close completes an HTTP client still waiting for its first stream") {
        with(testScope) {
            val f = HttpFixture(this)
            val client = KinuvoClient("wss://example.test/ws", "Device", transport = f.transport, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                val connecting = async { runCatching { client.connect() } }
                f.bodies.receive()
                client.close(); runCurrent()
                assertTrue(connecting.await().isFailure)
            } finally { client.close(); f.close() }
        }
    }

    test("cancelling voice sends one cancellation bound to its stream and request") {
        with(testScope) {
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val body = ByteChannel(autoFlush = true)
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        when (request.url.encodedPath) {
                            "/events" -> respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                            "/operations/voice.transcribe" -> { started.complete(Unit); awaitCancellation() }
                            "/operations/voice.cancel" -> {
                                assertEquals("s", request.headers[StreamEvents.StreamHeader])
                                assertTrue(request.body.toString().contains("voice-request"))
                                cancelled.complete(Unit)
                                respond("{}")
                            }
                            else -> error("Unexpected request")
                        }
                    }
                }
            }
            val transport = HttpTransport("https://example.test", "token", http)
            try {
                val stream = async { transport.connect() }
                body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                runCurrent()
                val voice = async { transport.call(VoiceOperations.Transcribe, TranscribeParams("audio"), requestId = "voice-request") }
                started.await()
                voice.cancelAndJoin()
                assertTrue(cancelled.isCompleted)
                stream.cancelAndJoin()
            } finally { transport.dispose(); http.close() }
        }
    }

}
