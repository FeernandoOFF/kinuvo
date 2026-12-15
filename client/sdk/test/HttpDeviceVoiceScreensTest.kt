@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package kinuvo.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.client.engine.mock.toByteArray
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.*
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.computer.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.runtime.DeviceCall
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.screen.*
import kinuvo.protocol.surface.UiCatalog
import kinuvo.protocol.voice.*
import kinuvo.sources.clockOf
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

private class DeviceHttp(private val scope: TestScope, backgroundScoped: Boolean = false) {
    val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
    val requests = mutableListOf<HttpRequestData>()
    var respondTo: suspend (HttpRequestData) -> String = { "{}" }
    val http = HttpClient(MockEngine) {
        engine {
            dispatcher = StandardTestDispatcher(scope.testScheduler)
            addHandler { request ->
                requests += request
                when (request.url.encodedPath) {
                    "/auth/device" -> respond(ProtocolJson.encodeToString(BootstrapResult.serializer(), BootstrapResult("token",
                        ConnectionDescription(operations = emptyList(), events = emptyList(), granted = emptySet(), serverName = "Server", capabilities = ServerCapabilities("server")))))
                    "/events" -> {
                        val body = ByteChannel(autoFlush = true)
                        bodies.send(body)
                        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                    }
                    else -> respond(respondTo(request))
                }
            }
        }
    }
    val transport = HttpTransport("https://example.test", "token", http, backgroundScoped = backgroundScoped, clock = clockOf { scope.testScheduler.currentTime }, reconnectDelay = { 1.seconds })
    fun client(register: Boolean = true, read: suspend (DeviceToolRequest) -> DeviceToolResult = { DeviceToolResult(DeviceToolStatus.Ready) },
        act: suspend (ComputerRequest) -> ComputerResult = { ComputerResult(DeviceToolStatus.Ready) }) =
        KinuvoClient("https://example.test", "Phone", token = "token", deviceTools = { setOf(DeviceToolKind.Contacts) },
            uiCatalogs = listOf(UiCatalog("phone")), deviceRead = read, computer = act, registerDeviceTools = register,
            transport = transport, dispatcher = StandardTestDispatcher(scope.testScheduler))
    suspend fun open(id: String = "s", resumed: Boolean = false): ByteChannel = bodies.receive().also {
        it.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"$id\",\"epoch\":\"e\",\"resumed\":$resumed}\n\n")
    }
    suspend fun call(body: ByteChannel, id: String = "call", deadline: Long = 60_000, operation: String = DeviceOperations.Read.name,
        params: kotlinx.serialization.json.JsonElement = ProtocolJson.encodeToJsonElement(DeviceToolRequest.serializer(), DeviceToolRequest(DeviceToolKind.Contacts))) {
        val call = DeviceCall(id, operation, 7, deadline, params)
        body.writeStringUtf8("event: kinuvo:deviceCall\nid: s:1\ndata: ${ProtocolJson.encodeToString(DeviceCall.serializer(), call)}\n\n")
    }
    fun posts(name: String) = requests.filter { it.url.encodedPath == "/operations/$name" }
    val answers get() = requests.filter { it.url.encodedPath.startsWith("/device-calls/") }
    suspend fun close(client: KinuvoClient? = null) { client?.close(); transport.dispose(); http.close(); scope.runCurrent() }
}

val HttpDeviceVoiceScreensTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a call queued before readiness runs once and answers with its stream and election") {
        with(testScope) {
            val f = DeviceHttp(this)
            val release = CompletableDeferred<Unit>()
            var reads = 0
            f.respondTo = { if (it.url.encodedPath == "/operations/device.tools") release.await(); "{}" }
            val client = f.client(read = { reads++; DeviceToolResult(DeviceToolStatus.Ready) })
            try {
                val connecting = async { client.connect() }
                val body = f.open()
                f.call(body); f.call(body)
                runCurrent()
                assertFalse(connecting.isCompleted)
                assertEquals(0, reads)
                release.complete(Unit)
                connecting.await(); runCurrent()
                assertEquals(1, reads)
                val answer = f.answers.single()
                assertEquals("s", answer.headers[StreamEvents.StreamHeader])
                assertEquals(7L, ProtocolJson.decodeFromString(DeviceCallAnswer.serializer(), answer.body.toByteArray().decodeToString()).generation)
            } finally { f.close(client) }
        }
    }

    for (resume in listOf(false, true)) test("a callback finishing after ${if (resume) "resume" else "rotation"} cannot answer or run twice") {
        with(testScope) {
            val f = DeviceHttp(this)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            val client = f.client(read = {
                reads++; started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                DeviceToolResult(DeviceToolStatus.Ready)
            })
            try {
                val connecting = async { client.connect() }
                val body = f.open(); connecting.await()
                f.call(body); started.await()
                if (resume) body.close() else f.transport.replaceCredential("rotated")
                runCurrent()
                if (resume) { advanceTimeBy(1_000); runCurrent() }
                val next = f.open(if (resume) "s" else "new", resume)
                runCurrent()
                if (resume) f.call(next)
                release.complete(Unit); runCurrent()
                assertEquals(1, reads)
                assertTrue(f.answers.isEmpty(), "a lost answer is never moved to another opening")
                assertEquals(2, f.posts(DeviceOperations.Tools.name).size)
                assertEquals(2, f.posts("surfaces.catalogs").size)
                assertEquals(2, f.posts(DeviceOperations.Presence.name).size)
            } finally { release.complete(Unit); f.close(client) }
        }
    }

    test("an expired callback is cancelled without blocking events and sends no late answer") {
        with(testScope) {
            val f = DeviceHttp(this)
            var stopped = false
            val client = f.client(read = { try { awaitCancellation() } finally { stopped = true } })
            try {
                val connecting = async { client.connect() }
                val body = f.open(); connecting.await()
                f.call(body, deadline = 100)
                val event = async(start = CoroutineStart.UNDISPATCHED) { client.events(DeviceOperations.DevicesChanged).first() }
                body.writeStringUtf8("event: kinuvo:event\nid: s:2\ndata: {\"name\":\"devices.changed\",\"payload\":{}}\n\n")
                event.await()
                advanceTimeBy(100); runCurrent()
                assertTrue(stopped)
                assertTrue(f.answers.isEmpty())
                f.call(body, id = "late", deadline = 50); runCurrent()
                assertTrue(f.answers.isEmpty())
            } finally { f.close(client) }
        }
    }

    test("a background notification instance never elects itself, including updates and resume") {
        with(testScope) {
            val foreground = DeviceHttp(this)
            val background = DeviceHttp(this, backgroundScoped = true)
            var backgroundReads = 0
            val a = foreground.client()
            val b = background.client(register = false, read = { backgroundReads++; DeviceToolResult(DeviceToolStatus.Ready) })
            b.setActive(false)
            try {
                val first = async { a.connect() }; val second = async { b.connect() }
                foreground.open("a"); val body = background.open("b")
                first.await(); second.await()
                b.updateDeviceTools()
                assertFailsWith<IllegalStateException> { b.call(DeviceOperations.Tools, DeviceToolsParams(emptySet())) }
                background.call(body)
                body.close(); runCurrent(); advanceTimeBy(1_000); runCurrent()
                background.open("b", true); runCurrent()
                assertEquals(1, foreground.posts(DeviceOperations.Tools.name).size)
                assertTrue(background.posts(DeviceOperations.Tools.name).isEmpty())
                assertEquals(0, backgroundReads)
                assertEquals("a", foreground.transport.connectedStream.value)
            } finally { foreground.close(a); background.close(b) }
        }
    }

    test("voice controls queue before POST and cancellation bypasses the queue") {
        with(testScope) {
            val f = DeviceHttp(this)
            val release = CompletableDeferred<Unit>()
            f.respondTo = { if (it.url.encodedPath.endsWith("voice.call.pause")) release.await(); "{}" }
            val client = f.client()
            try {
                val connecting = async { client.connect() }; f.open(); connecting.await()
                val pause = async { client.call(VoiceOperations.CallPause, LiveCallRef("call")) }
                runCurrent()
                val resume = async { client.call(VoiceOperations.CallResume, LiveCallRef("call")) }
                val end = async { client.call(VoiceOperations.CallEnd, LiveCallRef("call")) }
                runCurrent()
                assertTrue(f.posts(VoiceOperations.CallResume.name).isEmpty())
                assertTrue(f.posts(VoiceOperations.CallEnd.name).isEmpty())
                client.call(VoiceOperations.Cancel, CancelVoiceParams("recording"))
                assertEquals(1, f.posts(VoiceOperations.Cancel.name).size)
                release.complete(Unit); pause.await(); resume.await(); end.await()
                assertEquals(listOf("voice.call.pause", "voice.cancel", "voice.call.resume", "voice.call.end"),
                    f.requests.map { it.url.encodedPath.substringAfterLast('/') }.filter { it.startsWith("voice.") })
            } finally { release.complete(Unit); f.close(client) }
        }
    }

    test("voice cancel has a separate POST slot when all ordinary SDK slots are busy") {
        with(testScope) {
            val f = DeviceHttp(this)
            f.respondTo = { if (it.url.encodedPath.endsWith("voice.transcribe")) awaitCancellation(); "{}" }
            val client = f.client()
            val work = mutableListOf<Deferred<String>>()
            try {
                val connecting = async { client.connect() }; f.open(); connecting.await()
                repeat(MAX_CONCURRENT_REQUESTS - 1) { work += async { client.call(VoiceOperations.Transcribe, TranscribeParams("audio")) } }
                runCurrent()
                assertEquals(MAX_CONCURRENT_REQUESTS - 1, f.posts(VoiceOperations.Transcribe.name).size)
                client.call(VoiceOperations.Cancel, CancelVoiceParams("early"))
                assertEquals(1, f.posts(VoiceOperations.Cancel.name).size)
            } finally { work.forEach { it.cancelAndJoin() }; f.close(client) }
        }
    }

    test("voice cancellation stays on its original detached stream and credential") {
        with(testScope) {
            val f = DeviceHttp(this)
            val started = CompletableDeferred<Unit>()
            f.respondTo = { if (it.url.encodedPath.endsWith("voice.transcribe")) { started.complete(Unit); awaitCancellation() }; "{}" }
            try {
                val stream = async { f.transport.connect() }
                val body = f.open(); runCurrent()
                val voice = async { f.transport.call(VoiceOperations.Transcribe, TranscribeParams("audio"), requestId = "recording") }
                started.await()
                body.close(); stream.await()
                f.transport.replaceCredential("new-token")
                voice.cancelAndJoin()
                val cancel = f.posts(VoiceOperations.Cancel.name).single()
                assertEquals("s", cancel.headers[StreamEvents.StreamHeader])
                assertEquals("Bearer token", cancel.headers[HttpHeaders.Authorization])
                assertEquals("recording", ProtocolJson.decodeFromString(CancelVoiceParams.serializer(), cancel.body.toByteArray().decodeToString()).requestId)
            } finally { f.close() }
        }
    }

    test("input queued while detached is refused when a replacement stream opens") {
        with(testScope) {
            val f = DeviceHttp(this)
            val client = f.client()
            try {
                val connecting = async { client.connect() }; val body = f.open(); connecting.await()
                body.close(); runCurrent()
                val request = ScreenInputRequest("old-watch", ScreenInput(ScreenFrameAck("old-watch", "epoch", 1), "geometry", 1, 1, emptyList()))
                val input = async { runCatching { ScreensClient(client).input(request) } }
                runCurrent(); assertFalse(input.isCompleted)
                f.transport.replaceCredential("replacement"); runCurrent()
                f.open("replacement"); runCurrent()
                assertIs<DisconnectedException>(input.await().exceptionOrNull())
                assertTrue(f.posts(ScreenOperations.Input.name).isEmpty())
            } finally { f.close(client) }
        }
    }

    test("screen acknowledgements survive resume without duplicate POSTs and input is never retried") {
        with(testScope) {
            val f = DeviceHttp(this)
            val client = f.client()
            val screens = ScreensClient(client)
            val ack = ScreenFrameAck("watch", "epoch", 1)
            f.respondTo = { if (it.url.encodedPath.endsWith("screens.input")) error("lost response"); "{}" }
            try {
                val connecting = async { client.connect() }; val body = f.open(); connecting.await()
                screens.ack(ack); screens.ack(ack)
                body.close(); runCurrent(); advanceTimeBy(1_000); runCurrent()
                f.open(resumed = true); runCurrent()
                screens.ack(ack)
                assertEquals(1, f.posts(ScreenOperations.Ack.name).size)
                val input = ScreenInputRequest("watch", ScreenInput(ack, "geometry", 1, 1, emptyList()))
                assertTrue(runCatching { screens.input(input) }.isFailure)
                assertEquals(1, f.posts(ScreenOperations.Input.name).size)
                f.transport.replaceCredential("new"); runCurrent(); f.open("new"); runCurrent()
                screens.ack(ack)
                assertEquals(2, f.posts(ScreenOperations.Ack.name).size)
            } finally { f.close(client) }
        }
    }
}
