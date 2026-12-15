@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.app.LiveCallVoiceChatTestFixture.FakePeer
import kinuvo.app.LiveCallVoiceChatTestFixture.Audio
import kinuvo.app.LiveCallVoiceChatTestFixture.Fixture
import kinuvo.app.LiveCallVoiceChatTestFixture.RecordingChat

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.session.*
import kinuvo.client.ConnectionState
import kinuvo.client.KinuvoClient
import kinuvo.client.HttpTransport
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlin.time.Duration.Companion.seconds
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

private class LiveCallVoiceChatTestFixture {
    class FakePeer(val log: MutableList<String>) : LiveCallPeer {
        override val state = MutableStateFlow(LivePeerState.Connecting)
        override val levels = MutableStateFlow(LiveCallLevels())
        var offerFailure: String? = null
        var accepted: String? = null
        var closed = false
        override suspend fun createOffer(): String { offerFailure?.let { throw LiveCallException(it) }; return "offer" }
        override suspend fun accept(answerSdp: String) { accepted = answerSdp }
        override fun setMuted(muted: Boolean) { log += "peer.mute($muted)" }
        override fun setSpeakerMuted(muted: Boolean) { log += "peer.speaker(${!muted})" }
        override fun close() { closed = true; log += "peer.close" }
    }

    class Audio(val peer: FakePeer?, val supported: Boolean = true) : LiveAudio {
        override val callPeerSupported get() = supported
        override fun createCallPeer() = peer
        override fun authorizeAudio(completion: (String?) -> Unit) = completion(null)
        val cues = mutableListOf<ByteArray>()
        override fun playCue(pcm: ByteArray, sampleRate: Int) { cues += pcm }
    }

    class Fixture(private val scope: TestScope, useHttp: Boolean = false) {
        val log = mutableListOf<String>()
        val peer = FakePeer(log)
        val audio = Audio(peer)
        val frames = Channel<ServerEvent>(Channel.UNLIMITED)
        val offers = mutableListOf<LiveCallParams>()
        val peerStates = mutableListOf<LivePeerState>()
        var answerFailure: String? = null
        val connection = object : ScriptRuntime(frames) {
            override suspend fun handle(r: ScriptRequest) {
                log += "call ${r.method}"
                var failure: String? = null
                val payload = when (r.method) {
                    "bootstrap" -> ProtocolJson.encodeToJsonElement(bootstrapResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                    VoiceOperations.CallStart.name -> {
                        offers += ProtocolJson.decodeFromJsonElement(VoiceOperations.CallStart.params, r.params)
                        failure = answerFailure
                        ProtocolJson.encodeToJsonElement(LiveCallAnswer("call", "answer"))
                    }
                    VoiceOperations.CallPeer.name -> { peerStates += ProtocolJson.decodeFromJsonElement(VoiceOperations.CallPeer.params, r.params).state; buildJsonObject {} }
                    else -> buildJsonObject {}
                }
                if (failure != null) r.complete(Outcome.Failed(WireError(WireErrorCode.Internal, failure))) else r.complete(Outcome.Ok(payload))
            }
            override suspend fun close() {}
        }
        var beforeHttpMethod: suspend (String) -> Unit = {}
        private val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
        private val http = if (useHttp) HttpClient(MockEngine) {
            engine {
                dispatcher = StandardTestDispatcher(scope.testScheduler)
                addHandler { request ->
                    when (val path = request.url.encodedPath) {
                        "/auth/device" -> respond(ProtocolJson.encodeToString(BootstrapResult.serializer(), BootstrapResult("token",
                            ConnectionDescription(operations = emptyList(), events = emptyList(), granted = emptySet(), serverName = "Server", capabilities = ServerCapabilities("server")))))
                        "/events" -> {
                            val body = ByteChannel(autoFlush = true)
                            bodies.send(body)
                            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                        }
                        else -> {
                            val method = path.substringAfterLast('/')
                            beforeHttpMethod(method)
                            log += "call $method"
                            if (method == VoiceOperations.CallStart.name) {
                                offers += ProtocolJson.decodeFromString(VoiceOperations.CallStart.params, request.body.toByteArray().decodeToString())
                                respond(ProtocolJson.encodeToString(LiveCallAnswer.serializer(), LiveCallAnswer("call", "answer")))
                            } else respond("{}")
                        }
                    }
                }
            }
        } else null
        val transport = http?.let { HttpTransport("https://example.test", "token", it, reconnectDelay = { 1.seconds }) }
        suspend fun stream(id: String = "s", resumed: Boolean = false) = bodies.receive().also {
            it.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"$id\",\"epoch\":\"e\",\"resumed\":$resumed}\n\n")
        }
        suspend fun disposeHttp() { transport?.dispose(); http?.close() }
        val client = KinuvoClient("local:test", "test", transport = transport ?: DirectTransport(connection, "", backgroundScoped = true, dispatcher = StandardTestDispatcher(scope.testScheduler)), dispatcher = StandardTestDispatcher(scope.testScheduler))
        val server = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), object : DeviceReader {
            override val kinds = emptyList<String>()
            override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
            override fun read(requestJson: String, completion: (String) -> Unit) {}
        }))
        val chat = LiveCallVoiceChat(server, audio) { AgentId("agent") to SessionId("session") }

        fun update(update: LiveCallUpdate) { frames.trySend(ServerEvent(VoiceOperations.CallUpdate.name, ProtocolJson.encodeToJsonElement(VoiceOperations.CallUpdate.payload, update))) }
        suspend fun open() { client.connect(); server.open(client, "local:test") }
        suspend fun close() {
            chat.end(); scope.runCurrent()
            server.close(); client.close(); disposeHttp(); scope.runCurrent()
            Dispatchers.resetMain()
        }
    }

    fun TestScope.fixture(): Fixture {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        return Fixture(this)
    }

    class RecordingChat : VoiceChat {
        var starts = 0
        override val state = MutableStateFlow(VoiceChatState())
        override fun start() { starts++ }
        override fun end() {}
        override fun pause() {}
        override fun resume() {}
        override fun hold() {}
        override fun letGo() {}
        override fun speaker(on: Boolean) {}
        override fun background() {}
        override fun foreground() {}
    }
}

val LiveCallVoiceChatTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("HTTP voice keeps its peer on resume and reconciles a lost stream without another start", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val f = Fixture(this, useHttp = true)
            try {
                val connecting = async { f.open() }
                val body = f.stream(); connecting.await()
                f.chat.start(); runCurrent()
                assertEquals(1, f.offers.size)
                assertEquals("answer", f.peer.accepted)
                body.close(); runCurrent()
                assertFalse(f.peer.closed)
                advanceTimeBy(1_000); runCurrent()
                f.stream(resumed = true); runCurrent()
                assertFalse(f.peer.closed)
                assertEquals(1, f.offers.size)
                f.transport!!.replaceCredential("rotated"); runCurrent()
                f.stream("new"); runCurrent()
                assertTrue(f.peer.closed)
                assertNotNull(f.chat.state.value.error)
                assertEquals(1, f.offers.size, "a lost call needs a new user start")
            } finally { f.close() }
        }
    }

    test("ending after resumed opening but before presence completes reaches retained call", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val f = Fixture(this, useHttp = true)
            val presenceEntered = CompletableDeferred<Unit>()
            val releasePresence = CompletableDeferred<Unit>()
            try {
                val connecting = async { f.open() }
                val body = f.stream(); connecting.await()
                f.chat.start(); runCurrent()
                assertEquals(1, f.offers.size)
                f.beforeHttpMethod = { method ->
                    if (method == DeviceOperations.Presence.name) {
                        presenceEntered.complete(Unit)
                        releasePresence.await()
                    }
                }
                body.close(); runCurrent()
                advanceTimeBy(1_000); runCurrent()
                f.stream(resumed = true); runCurrent()
                assertTrue(presenceEntered.isCompleted)
                assertEquals(2L, f.client.streamOpenings!!.value!!.generation)
                assertTrue(f.client.state.value is ConnectionState.Disconnected)
                f.chat.end(); runCurrent()
                assertTrue(f.peer.closed)
                releasePresence.complete(Unit); runCurrent()
                assertTrue(f.client.state.value is ConnectionState.Connected)
                assertEquals(1, f.log.count { it == "call ${VoiceOperations.CallEnd.name}" })
            } finally { releasePresence.complete(Unit); f.close() }
        }
    }

    test("pending hang-up survives reconnect setup longer than three seconds", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val f = Fixture(this, useHttp = true)
            val presenceEntered = CompletableDeferred<Unit>()
            val releasePresence = CompletableDeferred<Unit>()
            try {
                val connecting = async { f.open() }
                val body = f.stream(); connecting.await()
                f.chat.start(); runCurrent()
                assertEquals(1, f.offers.size)
                f.beforeHttpMethod = { method ->
                    if (method == DeviceOperations.Presence.name) {
                        presenceEntered.complete(Unit)
                        releasePresence.await()
                    }
                }
                body.close(); runCurrent()
                f.chat.end(); runCurrent()
                advanceTimeBy(1_000); runCurrent()
                f.stream(resumed = true); runCurrent()
                assertTrue(presenceEntered.isCompleted)
                assertEquals(2L, f.client.streamOpenings!!.value!!.generation)
                assertTrue(f.client.state.value is ConnectionState.Disconnected)
                advanceTimeBy(3_001); runCurrent()
                assertTrue(f.peer.closed)
                releasePresence.complete(Unit); runCurrent()
                assertTrue(f.client.state.value is ConnectionState.Connected)
                assertEquals(1, f.log.count { it == "call ${VoiceOperations.CallEnd.name}" })
            } finally { releasePresence.complete(Unit); f.close() }
        }
    }

    suspend fun TestScope.detachedEnd(f: Fixture, next: suspend () -> Unit) {
        val connecting = async { f.open() }
        val body = f.stream(); connecting.await()
        f.chat.start(); runCurrent()
        body.close(); runCurrent()
        f.chat.end(); runCurrent()
        assertTrue(f.peer.closed)
        advanceTimeBy(1_000); runCurrent()
        next()
        runCurrent()
    }
    val ends = "call ${VoiceOperations.CallEnd.name}"

    test("ending during an HTTP drop ends the retained call once after the same stream resumes", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val f = Fixture(this, useHttp = true)
            try {
                detachedEnd(f) { f.stream(resumed = true) }
                assertEquals(1, f.log.count { it == ends })
                f.stream("other", resumed = false); runCurrent()
                assertEquals(1, f.log.count { it == ends })
            } finally { f.close() }
        }
    }

    test("ending during an HTTP drop sends nothing when a fresh stream replaces it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val f = Fixture(this, useHttp = true)
            try {
                detachedEnd(f) { f.stream("new") }
                assertEquals(0, f.log.count { it == ends })
            } finally { f.close() }
        }
    }

    test("a call started after the resume is not ended by the stale hang-up", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val f = Fixture(this, useHttp = true)
            try {
                var body: ByteChannel? = null
                detachedEnd(f) { body = f.stream(resumed = true) }
                assertEquals(1, f.log.count { it == ends })
                f.chat.start(); runCurrent()
                assertEquals(2, f.offers.size)
                body!!.close(); runCurrent()
                advanceTimeBy(1_000); runCurrent()
                f.stream(resumed = true); runCurrent()
                assertEquals(1, f.log.count { it == ends })
                assertNotEquals(VoicePhase.Off, f.chat.state.value.phase)
            } finally { f.close() }
        }
    }

    testFixture { LiveCallVoiceChatTestFixture() } asContextForEach {
        test("holds the call and maps server updates", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.start()
                        runCurrent()
                        assertEquals(listOf(LiveCallParams(AgentId("agent"), SessionId("session"), "offer")), f.offers)
                        assertEquals("answer", f.peer.accepted)
                        assertEquals(VoicePhase.Starting, f.chat.state.value.phase)
                        assertTrue(f.chat.state.value.live)
                        assertEquals(listOf(LivePeerState.Connecting), f.peerStates)

                        f.peer.state.value = LivePeerState.Connected
                        f.update(LiveCallUpdate.Phase("other", LiveCallPhase.Speaking))
                        runCurrent()
                        assertEquals(listOf(LivePeerState.Connecting, LivePeerState.Connected), f.peerStates)
                        assertEquals(VoicePhase.Starting, f.chat.state.value.phase)

                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        runCurrent()
                        assertEquals(VoicePhase.Listening, f.chat.state.value.phase)
                        assertEquals(1, f.audio.cues.count { it.contentEquals(VoiceCue.Ready.pcm(24_000)) })

                        f.update(LiveCallUpdate.Transcript("call", "u1", "What's the weather", user = true, final = false))
                        f.update(LiveCallUpdate.Transcript("call", "a1", "Checking", user = false))
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Thinking))
                        runCurrent()
                        assertEquals("What's the weather", f.chat.state.value.heard)
                        assertEquals("Checking", f.chat.state.value.caption)
                        assertEquals(VoicePhase.Thinking, f.chat.state.value.phase)

                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Speaking))
                        f.peer.levels.value = LiveCallLevels(input = 0.2f, output = 0.6f)
                        runCurrent()
                        assertEquals(VoicePhase.Speaking, f.chat.state.value.phase)
                        assertEquals(0.2f, f.chat.state.value.inputLevel)
                        assertEquals(0.6f, f.chat.state.value.outputLevel)

                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        runCurrent()
                        assertEquals(VoicePhase.Listening, f.chat.state.value.phase)
                        assertFalse(f.peer.closed)
                    } finally { f.close() }
                }
            }
        }

        test("pause mutes the microphone at once then tells the server", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.start()
                        runCurrent()
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        runCurrent()
                        f.log.clear()
                        f.chat.pause()
                        assertEquals(listOf("peer.mute(true)"), f.log)
                        assertTrue(f.chat.state.value.paused)
                        runCurrent()
                        assertEquals(listOf("peer.mute(true)", "call ${VoiceOperations.CallPause.name}"), f.log)
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Paused))
                        runCurrent()
                        assertTrue(f.chat.state.value.paused)
                        assertEquals(VoicePhase.Listening, f.chat.state.value.phase)

                        f.log.clear()
                        f.chat.resume()
                        assertEquals(listOf("peer.mute(false)"), f.log)
                        runCurrent()
                        assertEquals("call ${VoiceOperations.CallResume.name}", f.log.last())
                        assertFalse(f.chat.state.value.paused)
                    } finally { f.close() }
                }
            }
        }

        test("paused before attach starts muted and tells the server once attached", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.start()
                        f.chat.pause()
                        runCurrent()
                        assertTrue(f.chat.state.value.paused)
                        assertTrue("peer.mute(true)" in f.log)
                        assertTrue(f.log.none { it == "call ${VoiceOperations.CallPause.name}" })
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        runCurrent()
                        assertTrue(f.log.any { it == "call ${VoiceOperations.CallPause.name}" })
                    } finally { f.close() }
                }
            }
        }

        test("end tells the server then closes the peer", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.start()
                        runCurrent()
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        runCurrent()
                        f.log.clear()
                        f.chat.end()
                        assertEquals(VoicePhase.Off, f.chat.state.value.phase)
                        assertNull(f.chat.state.value.error)
                        assertFalse(f.chat.state.value.live)
                        runCurrent()
                        assertEquals(listOf("peer.mute(true)", "call ${VoiceOperations.CallEnd.name}", "peer.close"), f.log)
                        assertTrue(f.audio.cues.any { it.contentEquals(VoiceCue.Ended.pcm(24_000)) })
                    } finally { f.close() }
                }
            }
        }

        test("a failed peer ends the call with an error", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.start()
                        runCurrent()
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        runCurrent()
                        f.peer.state.value = LivePeerState.Failed
                        runCurrent()
                        assertEquals(LivePeerState.Failed, f.peerStates.last())
                        assertEquals(VoicePhase.Off, f.chat.state.value.phase)
                        assertTrue(f.chat.state.value.live)
                        assertNotNull(f.chat.state.value.error)
                        assertTrue(f.log.contains("call ${VoiceOperations.CallEnd.name}"))
                        assertTrue(f.peer.closed)
                    } finally { f.close() }
                }
            }
        }

        test("server ended with an error keeps it without ending again", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.start()
                        runCurrent()
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        f.update(LiveCallUpdate.Ended("call", "The model went away"))
                        runCurrent()
                        assertEquals("The model went away", f.chat.state.value.error)
                        assertTrue(f.chat.state.value.live)
                        assertTrue(f.peer.closed)
                        assertTrue(f.log.none { it == "call ${VoiceOperations.CallEnd.name}" })
                    } finally { f.close() }
                }
            }
        }

        test("server ended cleanly leaves the call", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.start()
                        runCurrent()
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        f.update(LiveCallUpdate.Ended("call"))
                        runCurrent()
                        assertEquals(VoicePhase.Off, f.chat.state.value.phase)
                        assertNull(f.chat.state.value.error)
                        assertTrue(f.peer.closed)
                        assertTrue(f.log.none { it == "call ${VoiceOperations.CallEnd.name}" })
                    } finally { f.close() }
                }
            }
        }

        test("peer and server start failures are shown", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.peer.offerFailure = "No microphone found."
                        f.chat.start()
                        runCurrent()
                        assertEquals("No microphone found.", f.chat.state.value.error)
                        assertTrue(f.peer.closed)
                        assertTrue(f.offers.isEmpty())
                        f.chat.end()

                        f.peer.offerFailure = null
                        f.peer.closed = false
                        f.answerFailure = "Sign in to ChatGPT first"
                        f.chat.start()
                        runCurrent()
                        assertEquals("Sign in to ChatGPT first", f.chat.state.value.error)
                        assertTrue(f.peer.closed)
                        assertNull(f.peer.accepted)
                    } finally { f.close() }
                }
            }
        }

        test("speaker and cues follow the speaker setting", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        f.chat.speaker(false)
                        f.chat.start()
                        runCurrent()
                        assertTrue("peer.speaker(false)" in f.log)
                        f.update(LiveCallUpdate.Phase("call", LiveCallPhase.Listening))
                        runCurrent()
                        assertTrue(f.audio.cues.none { it.contentEquals(VoiceCue.Ready.pcm(24_000)) })
                        f.chat.speaker(true)
                        assertEquals("peer.speaker(true)", f.log.last())
                    } finally { f.close() }
                }
            }
        }

        test("a device without a call peer cannot hold the call", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val f = fixture()
                    try {
                        f.open()
                        val chat = LiveCallVoiceChat(f.server, Audio(null)) { AgentId("agent") to SessionId("session") }
                        chat.start()
                        runCurrent()
                        assertNotNull(chat.state.value.error)
                    } finally { f.close() }
                }
            }
        }

        test("device held calls are used only when the server brokers them", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    try {
                        suspend fun pick(setup: VoiceSetup, held: Boolean = true): Pair<Int, Int> {
                            val speech = RecordingChat(); val brokered = RecordingChat()
                            val chat = PickedVoiceChat(speech, brokered.takeIf { held }, backgroundScope) { setup }
                            chat.start()
                            runCurrent()
                            return speech.starts to brokered.starts
                        }
                        assertEquals(0 to 1, pick(VoiceSetup(liveCalls = true)))
                        assertEquals(1 to 0, pick(VoiceSetup(liveCalls = true), held = false))
                        assertEquals(1 to 0, pick(VoiceSetup()))
                    } finally { Dispatchers.resetMain() }
                }
            }
        }

        test("starting while the server is asked which call to use does not start device speech", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    try {
                        val speech = RecordingChat(); val brokered = RecordingChat()
                        val selection = CompletableDeferred<Unit>()
                        val chat = PickedVoiceChat(speech, brokered, backgroundScope) { selection.await(); VoiceSetup(liveCalls = true) }
                        chat.start()
                        runCurrent()
                        chat.start()
                        assertEquals(0, speech.starts)
                        selection.complete(Unit)
                        runCurrent()
                        assertEquals(0 to 1, speech.starts to brokered.starts)
                    } finally { Dispatchers.resetMain() }
                }
            }
        }
    }
}
