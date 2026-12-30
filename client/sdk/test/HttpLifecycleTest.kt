@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package kinuvo.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.Cookie
import io.ktor.http.Url
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BrowserSessionParams
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.serializer
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.BrowserAuth
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.session.SessionPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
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
                if (it.url.encodedPath.endsWith("/close")) return@addHandler respond("", HttpStatusCode.NoContent)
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
                val resumed = f.requests.receive()
                assertEquals("s:1", resumed.headers[HttpHeaders.LastEventID])
                assertNull(resumed.headers[StreamEvents.ReplaceHeader])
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

    test("cancelling an opening callback resumes before any event was accepted") {
        with(testScope) {
            val f = HttpFixture(this)
            var openings = 0
            val owner = launch { f.transport.run(onOpened = { if (++openings == 1) awaitCancellation() }) }
            try {
                f.open(); runCurrent()
                f.requests.receive()
                assertEquals(1, openings)
                f.transport.watch(SessionOperations.Sessions, SessionListParams(AgentId("a")), SessionPage::apply)
                runCurrent()
                val resumed = f.requests.receive()
                assertEquals("s:0", resumed.headers[HttpHeaders.LastEventID])
                assertNull(resumed.headers[StreamEvents.ReplaceHeader])
                f.open(resumed = true); runCurrent()
                assertEquals(2, openings)
                assertEquals("s", f.transport.connectedStream.value)
            } finally { owner.cancelAndJoin(); f.close() }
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
                assertNull(f.requests.receive().headers[StreamEvents.ReplaceHeader])
                val lease = f.transport.acquireConnectionLease(); runCurrent()
                f.transport.setActive(false); runCurrent()
                assertEquals("s", f.transport.connectedStream.value)
                assertFalse(body.isClosedForWrite)
                lease.close(); lease.close(); runCurrent()
                assertNull(f.transport.connectedStream.value)
                f.transport.setActive(true); runCurrent()
                f.open("resumed"); runCurrent()
                assertEquals(StreamReset.Background, f.transport.opening.value?.reason)
                val replacement = f.requests.receive()
                assertNull(replacement.headers[HttpHeaders.LastEventID])
                assertEquals("s", replacement.headers[StreamEvents.ReplaceHeader])
                f.transport.dispose()
                assertTrue(owner.isCompleted)
                assertFailsWith<IllegalStateException> { f.transport.connect() }
            } finally { f.close() }
        }
    }

    for (source in listOf("resume", "configuration", "background")) for (closing in listOf("success", "failure", "timeout")) test("an attached $source conflict opens afresh after close $closing") {
        with(testScope) {
            val resume = source == "resume"
            val requests = Channel<HttpRequestData>(Channel.UNLIMITED)
            val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
            var attempts = 0
            var attached = true
            var closes = 0
            val ends = mutableListOf<StreamEnd>()
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        if (request.url.encodedPath.endsWith("/close")) {
                            assertEquals("/events/old/close", request.url.encodedPath)
                            assertEquals("Bearer token", request.headers[HttpHeaders.Authorization])
                            closes++
                            if (source == "background" && closes == 1) return@addHandler respond("offline", HttpStatusCode.ServiceUnavailable)
                            when (closing) {
                                "timeout" -> awaitCancellation()
                                "failure" -> return@addHandler respond("unavailable", HttpStatusCode.ServiceUnavailable)
                                else -> { attached = false; return@addHandler respond("", HttpStatusCode.NoContent) }
                            }
                        }
                        requests.send(request)
                        attempts++
                        val previous = request.headers[StreamEvents.ReplaceHeader] ?: request.headers[HttpHeaders.LastEventID]?.substringBefore(':')
                        if (previous == "old" && attached) respond("{\"code\":\"conflict\",\"message\":\"The predecessor is still attached\"}", HttpStatusCode.Conflict)
                        else ByteChannel(autoFlush = true).let { body ->
                            bodies.send(body)
                            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                        }
                    }
                }
                install(HttpRequestRetry) { retryOnServerErrors(maxRetries = 5) }
            }
            val transport = HttpTransport("https://example.test", "token", http, reconnectDelay = { 1.seconds })
            val owner = launch { transport.run(onEnded = { ends += it }) }
            try {
                bodies.receive().writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"old\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                runCurrent()
                requests.receive()
                if (resume) {
                    advanceTimeBy(30.seconds); runCurrent()
                    advanceTimeBy(1.seconds); runCurrent()
                } else if (source == "background") {
                    transport.setActive(false); runCurrent()
                    transport.setActive(true); runCurrent()
                } else {
                    transport.eventFamilies(setOf("devices.changed")); runCurrent()
                }
                val refused = requests.receive()
                assertEquals(if (resume) "old:0" else null, refused.headers[HttpHeaders.LastEventID])
                assertEquals(if (resume) null else "old", refused.headers[StreamEvents.ReplaceHeader])
                assertEquals(2, attempts)
                assertNull(transport.connectedStream.value)
                if (closing == "timeout") { advanceTimeBy(5.seconds); runCurrent() }
                assertEquals(if (source == "background") 2 else 1, closes)
                assertEquals(StreamEnd.Dropped, ends.last())
                advanceTimeBy(1.seconds); runCurrent()
                assertEquals(3, attempts)
                val retry = requests.receive()
                assertNull(retry.headers[StreamEvents.ReplaceHeader])
                assertNull(retry.headers[HttpHeaders.LastEventID])
                bodies.receive().writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"new\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                runCurrent()
                assertEquals("new", transport.connectedStream.value)
                assertEquals(when (source) {
                    "resume" -> StreamReset.Lost
                    "background" -> StreamReset.Background
                    else -> StreamReset.Configuration
                }, transport.opening.value?.reason)
            } finally { owner.cancelAndJoin(); transport.dispose(); http.close() }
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
            val client = KinuvoClient("https://example.test", "Device", token = "initial", transport = transport, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                val connecting = async { client.connect() }
                var body = bodies.receive()
                body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                connecting.await()
                assertEquals("fresh", client.token)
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

    test("a request made while the stream reopens for new subscriptions waits for it") {
        with(testScope) {
            val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        when (request.url.encodedPath) {
                            "/auth/device" -> respond(ProtocolJson.encodeToString(BootstrapResult.serializer(),
                                BootstrapResult("fresh", ConnectionDescription(operations = emptyList(), events = emptyList(), granted = emptySet(),
                                    serverName = "Fixture", capabilities = ServerCapabilities("fixture")))))
                            "/events" -> {
                                val body = ByteChannel(autoFlush = true)
                                bodies.send(body)
                                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                            }
                            "/operations/agents.list" -> respond("[]")
                            else -> respond("{}")
                        }
                    }
                }
            }
            val transport = HttpTransport("https://example.test", "initial", http)
            val client = KinuvoClient("https://example.test", "Device", token = "initial", transport = transport, dispatcher = StandardTestDispatcher(testScheduler))
            suspend fun open(resumed: Boolean) = bodies.receive()
                .writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":$resumed}\n\n")
            try {
                val connecting = async { client.connect() }
                open(resumed = false)
                connecting.await()
                transport.eventFamilies(setOf("devices.changed")); runCurrent()
                assertNull(transport.connectedStream.value)
                val request = async { client.call(AgentOperations.List, Unit) }
                runCurrent()
                assertFalse(request.isCompleted)
                open(resumed = true); runCurrent()
                assertEquals(emptyList(), request.await())
            } finally { client.close(); transport.dispose(); http.close(); runCurrent() }
        }
    }

    test("browser bootstrap forwards the requested catalog major and decodes the mismatch") {
        with(testScope) {
            val requested = CatalogVersion.Current + 1
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        assertEquals("/auth/session", request.url.encodedPath)
                        val params = ProtocolJson.decodeFromString(BrowserSessionParams.serializer(), request.body.toByteArray().decodeToString())
                        assertEquals(requested, params.catalogMajor)
                        respond("""{"code":"protocol_mismatch","message":"Incompatible catalog major","data":${CatalogVersion.Current}}""", HttpStatusCode.Conflict)
                    }
                }
            }
            val transport = HttpTransport("https://example.test", "", http, browserSession = true)
            try {
                val mismatch = assertFailsWith<ProtocolMismatchException> {
                    transport.bootstrap(BootstrapParams("browser", pairingCode = "pair", catalogMajor = requested))
                }
                assertEquals(CatalogVersion.Current, mismatch.server)
                assertNull(transport.catalog.value)
            } finally { transport.dispose(); http.close() }
        }
    }

    for (paired in listOf(false, true)) test("browser HTTP ${if (paired) "reconnects with a cookie" else "pairs"} and rotates its cookie") {
        with(testScope) {
            val description = ConnectionDescription(operations = emptyList(), events = emptyList(), granted = emptySet(),
                serverName = "Browser", capabilities = ServerCapabilities("browser"))
            val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
            val paths = mutableListOf<String>()
            val tokens = mutableListOf<String>()
            var cookie = if (paired) "existing" else null
            val cookies = AcceptAllCookiesStorage()
            if (paired) cookies.addCookie(Url("https://example.test"), Cookie(BrowserAuth.Cookie, "existing", path = "/", secure = true))
            val http = HttpClient(MockEngine) {
                install(HttpCookies) { storage = cookies }
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        paths += request.url.encodedPath
                        assertNull(request.headers[HttpHeaders.Authorization])
                        assertEquals(BrowserAuth.ClientVersion, request.headers[BrowserAuth.ClientHeader])
                        assertEquals(cookie?.let { "${BrowserAuth.Cookie}=$it" }, request.headers[HttpHeaders.Cookie])
                        when (request.url.encodedPath) {
                            "/auth/session" -> {
                                val params = ProtocolJson.decodeFromString(BrowserSessionParams.serializer(), request.body.toByteArray().decodeToString())
                                assertNull(params.token)
                                assertEquals(if (paired || paths.size > 1) null else "pair", params.pairingCode)
                                cookie = cookie ?: "paired"
                                respond("", HttpStatusCode.NoContent, headersOf(HttpHeaders.SetCookie,
                                    "${BrowserAuth.Cookie}=$cookie; Path=/; Secure; HttpOnly; SameSite=Strict"))
                            }
                            "/catalog" -> {
                                assertEquals(CatalogVersion.Current.toString(), request.headers[CatalogVersion.Header])
                                respond(ProtocolJson.encodeToString(ConnectionDescription.serializer(), description))
                            }
                            "/events" -> {
                                val body = ByteChannel(autoFlush = true)
                                bodies.send(body)
                                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                            }
                            "/auth/rotate" -> {
                                cookie = "rotated"
                                respond("", HttpStatusCode.NoContent, headersOf(HttpHeaders.SetCookie,
                                    "${BrowserAuth.Cookie}=$cookie; Path=/; Secure; HttpOnly; SameSite=Strict"))
                            }
                            "/operations/device.tools", "/operations/client.presence" -> respond("{}")
                            else -> error("Unexpected request: ${request.url.encodedPath}")
                        }
                    }
                }
            }
            val transport = HttpTransport("https://example.test", if (paired) "browser-session" else "", http, browserSession = true)
            val client = KinuvoClient("https://example.test", "Browser", token = if (paired) "browser-session" else null,
                pairingCode = "pair", onToken = { tokens += it }, transport = transport, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                val connecting = async { client.connect() }
                bodies.receive().writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                connecting.await()
                assertEquals("browser-session", client.token)
                assertEquals(listOf("/auth/session", "/catalog", "/events"), paths.take(3))
                val rotating = async { client.rotateToken() }
                bodies.receive().writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"new\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                runCurrent()
                rotating.await()
                assertEquals(StreamReset.Credential, client.streamOpenings?.value?.reason)
                assertEquals(listOf("browser-session", "browser-session"), tokens)
                assertEquals("browser-session", client.token)
                assertEquals("rotated", cookie)
                assertEquals("browser-session", transport.bootstrap(BootstrapParams("Browser", "stale")).token)
            } finally { client.close(); transport.dispose(); http.close(); runCurrent() }
        }
    }

    test("native HTTP rotation replaces the bearer credential") {
        with(testScope) {
            val requests = mutableListOf<HttpRequestData>()
            val http = HttpClient(MockEngine { request ->
                requests += request
                if (request.url.encodedPath == "/operations/device.rotateToken") respond("\"replacement\"")
                else respond(ProtocolJson.encodeToString(ConnectionDescription.serializer(), ConnectionDescription(
                    operations = emptyList(), events = emptyList(), granted = emptySet(), serverName = "Native", capabilities = ServerCapabilities("native"))))
            })
            val transport = HttpTransport("https://example.test", "original", http)
            try {
                assertEquals("replacement", transport.rotateToken())
                transport.discover()
                assertEquals(listOf("Bearer original", "Bearer replacement"), requests.map { it.headers[HttpHeaders.Authorization] })
            } finally { transport.dispose(); http.close() }
        }
    }

    for (stage in listOf("bootstrap", "stream")) for (retry in listOf(false, true)) {
        test("HTTP connect retry=$retry controls initial $stage failures") {
            with(testScope) {
                var failures = 0
                val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
                val http = HttpClient(MockEngine) {
                    install(HttpRequestRetry) { retryOnServerErrors(maxRetries = 5) }
                    engine {
                        dispatcher = StandardTestDispatcher(testScheduler)
                        addHandler { request ->
                            val path = request.url.encodedPath
                            if (path == if (stage == "bootstrap") "/auth/device" else "/events") {
                                failures++
                                if (failures <= 2) return@addHandler respond("offline", HttpStatusCode.ServiceUnavailable)
                            }
                            when (path) {
                                "/auth/device" -> respond(ProtocolJson.encodeToString(BootstrapResult.serializer(), BootstrapResult("fresh",
                                    ConnectionDescription(operations = emptyList(), events = emptyList(), granted = emptySet(),
                                        serverName = "Retry", capabilities = ServerCapabilities("retry")))))
                                "/events" -> {
                                    val body = ByteChannel(autoFlush = true)
                                    bodies.send(body)
                                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                                }
                                else -> respond("{}")
                            }
                        }
                    }
                }
                val transport = HttpTransport("https://example.test", "initial", http, reconnectDelay = { 1.seconds })
                val client = KinuvoClient("https://example.test", "Device", token = "initial", transport = transport,
                    dispatcher = StandardTestDispatcher(testScheduler))
                try {
                    val connecting = async { runCatching { client.connect(retry) } }
                    runCurrent()
                    assertEquals(1, failures)
                    if (retry) {
                        assertFalse(connecting.isCompleted)
                        advanceTimeBy(999); runCurrent(); assertEquals(1, failures)
                        advanceTimeBy(1); runCurrent(); assertEquals(2, failures)
                        assertFalse(connecting.isCompleted)
                        advanceTimeBy(1_000); runCurrent(); assertEquals(3, failures)
                        val body = bodies.receive()
                        body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                        assertEquals("Retry", connecting.await().getOrThrow().serverName)
                        body.close()
                        runCurrent(); advanceTimeBy(1_000); runCurrent()
                        assertTrue(bodies.tryReceive().isSuccess)
                    } else {
                        assertTrue(connecting.await().isFailure)
                        advanceTimeBy(10_000); runCurrent(); assertEquals(1, failures)
                    }
                } finally { client.close(); transport.dispose(); http.close(); runCurrent() }
            }
        }
    }

    test("close completes an HTTP client still waiting for its first stream") {
        with(testScope) {
            val f = HttpFixture(this)
            val client = KinuvoClient("https://example.test", "Device", transport = f.transport, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                val connecting = async { runCatching { client.connect() } }
                f.bodies.receive()
                client.close(); runCurrent()
                assertTrue(connecting.await().isFailure)
            } finally { client.close(); f.close() }
        }
    }

    test("close before the HTTP connection job starts completes connect and waiting calls") {
        with(testScope) {
            val f = HttpFixture(this)
            val client = KinuvoClient("https://example.test", "Device", transport = f.transport, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                val connecting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.connect() } }
                val calling = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.call(HttpTestOperations.Keyed, Unit) } }
                assertFalse(connecting.isCompleted)
                assertFalse(calling.isCompleted)
                assertTrue(f.requests.tryReceive().isFailure)
                client.close(); runCurrent()
                assertTrue(connecting.isCompleted)
                assertTrue(calling.isCompleted)
                assertTrue(connecting.await().exceptionOrNull() is DisconnectedException)
                assertTrue(calling.await().exceptionOrNull() is DisconnectedException)
                assertFailsWith<DisconnectedException> { client.call(HttpTestOperations.Keyed, Unit) }
                assertTrue(f.requests.tryReceive().isFailure)
            } finally { client.close(); f.close(); runCurrent() }
        }
    }

    for (initial in listOf(true, false)) test("HTTP ${if (initial) "initial stream rejection" else "stream closure"} ends the lifecycle until an explicit connect") {
        with(testScope) {
            var attempts = 0
            val body = ByteChannel(autoFlush = true)
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        when (request.url.encodedPath) {
                            "/auth/device" -> respond(ProtocolJson.encodeToString(BootstrapResult.serializer(), BootstrapResult("rejected",
                                ConnectionDescription(operations = emptyList(), events = emptyList(), granted = emptySet(),
                                    serverName = "Rejected", capabilities = ServerCapabilities("rejected")))))
                            "/events" -> {
                                attempts++
                                if (!initial && attempts == 1) respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                                else respond("{\"code\":\"forbidden\",\"message\":\"Rejected\"}", HttpStatusCode.Unauthorized)
                            }
                            else -> respond("{}")
                        }
                    }
                }
            }
            val transport = HttpTransport("https://example.test", "rejected", http)
            val client = KinuvoClient("https://example.test", "Device", token = "rejected", transport = transport,
                dispatcher = StandardTestDispatcher(testScheduler))
            try {
                val connecting = async { runCatching { client.connect(retry = true) } }
                if (!initial) {
                    body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                    assertEquals("Rejected", connecting.await().getOrThrow().serverName)
                    body.writeStringUtf8("event: kinuvo:closed\ndata: {\"code\":\"forbidden\",\"message\":\"Rejected\"}\n\n")
                }
                runCurrent()
                assertTrue(connecting.isCompleted)
                if (initial) assertTrue(connecting.await().exceptionOrNull() is AuthException)
                assertTrue((client.state.value as ConnectionState.Disconnected).rejected)
                val calling = async { runCatching { client.call(HttpTestOperations.Keyed, Unit) } }
                runCurrent()
                assertTrue(calling.isCompleted)
                assertTrue(calling.await().exceptionOrNull() is DisconnectedException)
                client.setActive(false); runCurrent()
                client.setActive(true); runCurrent()
                advanceTimeBy(60_000); runCurrent()
                assertEquals(1, attempts)
                val reconnecting = async { runCatching { client.connect() } }
                runCurrent()
                assertTrue(reconnecting.isCompleted)
                assertTrue(reconnecting.await().exceptionOrNull() is AuthException)
                assertEquals(2, attempts)
            } finally { client.close(); transport.dispose(); http.close(); runCurrent() }
        }
    }

    for (browser in listOf(false, true)) test("${if (browser) "browser" else "native"} rotation can close the old stream before returning its credential") {
        with(testScope) {
            val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
            val release = CompletableDeferred<Unit>()
            var body: ByteChannel? = null
            var rejected = false
            val http = HttpClient(MockEngine) {
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        if (request.url.encodedPath == "/events") {
                            val next = ByteChannel(autoFlush = true)
                            body = next
                            bodies.send(next)
                            respond(next, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                        } else {
                            body!!.writeStringUtf8("event: kinuvo:closed\ndata: {\"code\":\"forbidden\",\"message\":\"Rotated\"}\n\n")
                            release.await()
                            respond(if (browser) "{}" else "\"replacement\"")
                        }
                    }
                }
            }
            val transport = HttpTransport("https://example.test", if (browser) "browser-session" else "original", http, browserSession = browser)
            try {
                val owner = async { transport.run(onEnded = { rejected = it is StreamEnd.Closed }) }
                bodies.receive().writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"old\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                runCurrent()
                val rotating = async { transport.rotateToken() }
                runCurrent()
                assertFalse(rotating.isCompleted)
                assertFalse(owner.isCompleted)
                assertFalse(rejected)
                release.complete(Unit)
                assertEquals(if (browser) "browser-session" else "replacement", rotating.await())
                bodies.receive().writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"new\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                runCurrent()
                assertEquals("new", transport.connectedStream.value)
                assertEquals(StreamReset.Credential, transport.opening.value?.reason)
                assertFalse(owner.isCompleted)
                assertFalse(rejected)
                owner.cancelAndJoin()
            } finally { transport.dispose(); http.close(); runCurrent() }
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
