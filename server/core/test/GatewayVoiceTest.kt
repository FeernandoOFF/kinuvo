package kinuvo.server

import ai.koog.prompt.streaming.StreamFrame
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.ToolDevice
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.voice.CancelVoiceParams
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.LiveCallPhase
import kinuvo.protocol.voice.LiveCallRef
import kinuvo.protocol.voice.LiveCallUpdate
import kinuvo.protocol.voice.LivePeerParams
import kinuvo.protocol.voice.LivePeerState
import kinuvo.protocol.voice.SynthesizeParams
import kinuvo.protocol.voice.TranscribeParams
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.plugin.LiveCall
import kinuvo.server.plugin.LiveCallEvent
import kinuvo.server.plugin.LiveCallProvider
import kinuvo.server.plugin.LiveCallStart
import kinuvo.server.plugin.ReplyKind
import kinuvo.server.plugin.Transcriber
import kinuvo.server.plugin.VoiceContext
import kinuvo.server.plugin.VoiceProviders
import kinuvo.server.rpc.serverRoutes
import kinuvo.testing.harness.scriptedModel
import kinuvo.testing.testSources
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonElement


private class FakeLiveCalls(private val startup: Duration = Duration.ZERO, private val finishCancelled: Boolean = false, private val finishDelay: Duration = startup) : LiveCallProvider {
    val call = FakeLiveCall()
    var abandoned = false
    override suspend fun available() = true
    override suspend fun unavailable() = null
    override suspend fun start(context: VoiceContext, offerSdp: String): LiveCallStart {
        try { delay(startup) } catch (e: CancellationException) {
            abandoned = true
            if (!finishCancelled) throw e
            withContext(NonCancellable) { delay(finishDelay) }
        }
        return LiveCallStart("the-answer", call)
    }
}

private class FakeLiveCall : LiveCall {
    val events = Channel<LiveCallEvent>(Channel.UNLIMITED)
    val sent = Channel<String>(Channel.UNLIMITED)
    val stopped = CompletableDeferred<Unit>()
    private val ending = Channel<Unit>(Channel.UNLIMITED)
    override suspend fun run(onEvent: suspend (LiveCallEvent) -> Unit) {
        sent.send("run")
        coroutineScope {
            val writer = launch {
                ending.receive()
                sent.send("end")
                events.close()
            }
            try { for (event in events) onEvent(event) }
            finally { writer.cancel(); stopped.complete(Unit) }
        }
    }
    override suspend fun reply(id: String, text: String, kind: ReplyKind) {}
    override suspend fun notify(text: String) { sent.send("notify: $text") }
    override suspend fun pause() { sent.send("pause") }
    override suspend fun resume() { sent.send("resume") }
    override suspend fun end() { ending.send(Unit) }
    override suspend fun dispose() { sent.send("dispose"); events.close() }
}

private class Voice(val operations: OperationRuntime, val session: SessionInfo, val agent: kinuvo.protocol.agent.AgentId, scope: CoroutineScope) {
    val outbox: ReceiveChannel<ServerEvent> = scope.async { (operations.events(emptySet(), phone, "a") as Outcome.Ok).value }
        .let { opened -> flow { opened.await().collect { emit(it) } } }.produceIn(scope)

    suspend fun <P, R> invoke(type: RequestType<P, R>, params: P, stream: String? = "a", request: String? = null): Outcome<JsonElement> =
        operations.invoke(type.name, ProtocolJson.encodeToJsonElement(type.params, params), phone, stream, request)

    suspend fun <P, R> call(type: RequestType<P, R>, params: P): R =
        ProtocolJson.decodeFromJsonElement(type.result, (invoke(type, params) as? Outcome.Ok ?: error("${type.name}: ${invoke(type, params)}")).value)

    suspend fun update(): LiveCallUpdate {
        val event = outbox.receive()
        assertEquals(VoiceOperations.CallUpdate.name, event.name)
        return ProtocolJson.decodeFromJsonElement(VoiceOperations.CallUpdate.payload, event.payload)
    }

    fun start() = LiveCallParams(agent, session.id, "offer")
}

private val peers = object : PeerRegistry {
    override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = device
    override fun management(token: String) = false
    override fun toolDevices() = emptyList<ToolDevice>()
    override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "phone"
}

private suspend fun TestScope.withVoice(voice: VoiceProviders, block: suspend CoroutineScope.(Voice) -> Unit) = coroutineScope {
    val fixture = RuntimeFixture(voice = voice, sources = testSources())
    fixture.settings.liveVoiceEnabled = true
    val harness = fixture.runtime(scriptedModel { _, _ -> flow { emit(StreamFrame.TextDelta("ok")); emit(StreamFrame.End()) } })
    val session = harness.newSession(fixture.agent)
    val server = ServerRuntime(harness, peers, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
    server.start()
    try {
        val streams = CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        try {
            Voice(server.operations, session, fixture.agent.id, streams).also { server.operations.attach(phone, "a"); runCurrent() }.let { block(it) }
        } finally { streams.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin() }
    } finally { server.close() }
}

val GatewayVoiceTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a live call runs on the caller's stream: its updates arrive there and its controls reach the call") {
        with(testScope) {
            val calls = FakeLiveCalls()
            withVoice(VoiceProviders(liveCalls = calls)) { voice ->
                val noStream = voice.invoke(VoiceOperations.CallStart, voice.start(), stream = null)
                assertEquals(WireErrorCode.InvalidParams, (noStream as Outcome.Failed).error.code)

                val answer = voice.call(VoiceOperations.CallStart, voice.start())
                assertEquals("the-answer", answer.answerSdp)
                assertIs<Outcome.Failed>(voice.invoke(VoiceOperations.CallStart, voice.start()), "one call per stream")

                voice.call(VoiceOperations.CallPeer, LivePeerParams(answer.callId, LivePeerState.Connecting))
                assertEquals("run", calls.call.sent.receive())
                calls.call.events.send(LiveCallEvent.Ready)
                assertEquals(LiveCallUpdate.Phase(answer.callId, LiveCallPhase.Listening), voice.update())

                voice.call(VoiceOperations.CallPause, LiveCallRef("another-call"))
                voice.call(VoiceOperations.CallPause, LiveCallRef(answer.callId))
                voice.call(VoiceOperations.CallResume, LiveCallRef(answer.callId))
                voice.call(VoiceOperations.CallEnd, LiveCallRef(answer.callId))
                assertEquals(listOf("pause", "resume", "end"), List(3) { calls.call.sent.receive() }, "ordered, and another call's id is ignored")
            }
        }
    }

    test("the live call stops when its stream ends") {
        with(testScope) {
            val calls = FakeLiveCalls()
            withVoice(VoiceProviders(liveCalls = calls)) { voice ->
                val answer = voice.call(VoiceOperations.CallStart, voice.start())
                voice.call(VoiceOperations.CallPeer, LivePeerParams(answer.callId, LivePeerState.Connecting))
                assertEquals("run", calls.call.sent.receive())
                voice.outbox.cancel()
                calls.call.stopped.await()
            }
        }
    }

    test("a stream that ends while its live call starts stops the startup, and the start fails") {
        with(testScope) {
            val calls = FakeLiveCalls(startup = 5.seconds)
            withVoice(VoiceProviders(liveCalls = calls)) { voice ->
                val starting = async { voice.invoke(VoiceOperations.CallStart, voice.start()) }
                advanceTimeBy(1.seconds)
                voice.outbox.cancel()
                runCurrent()
                assertEquals(WireErrorCode.Unavailable, (starting.await() as Outcome.Failed).error.code)
                assertTrue(calls.abandoned, "the provider's startup was cancelled")
                advanceTimeBy(10.seconds)
                assertTrue(calls.call.sent.tryReceive().isFailure, "no call runs")
            }
        }
    }

    test("a provider result arriving after the stream ends is closed and never attached") {
        with(testScope) {
            val calls = FakeLiveCalls(startup = 5.seconds, finishCancelled = true)
            withVoice(VoiceProviders(liveCalls = calls)) { voice ->
                val starting = async { voice.invoke(VoiceOperations.CallStart, voice.start()) }
                advanceTimeBy(1.seconds)
                voice.outbox.cancel()
                runCurrent()
                assertTrue(calls.abandoned)
                advanceTimeBy(5.seconds)
                runCurrent()
                assertEquals(WireErrorCode.Unavailable, (starting.await() as Outcome.Failed).error.code)
                assertEquals("dispose", calls.call.sent.receive())
                assertTrue(calls.call.sent.tryReceive().isFailure, "the call never runs")
            }
        }
    }

    test("a provider result at the startup timeout boundary is disposed without running") {
        with(testScope) {
            val calls = FakeLiveCalls(startup = 20.seconds, finishCancelled = true, finishDelay = Duration.ZERO)
            withVoice(VoiceProviders(liveCalls = calls)) { voice ->
                val starting = async { voice.invoke(VoiceOperations.CallStart, voice.start()) }
                runCurrent()
                advanceTimeBy(20.seconds)
                runCurrent()
                assertTrue(calls.abandoned, "the timeout won before the provider returned its call")
                assertEquals(WireErrorCode.Unavailable, (starting.await() as Outcome.Failed).error.code)
                assertEquals("dispose", calls.call.sent.receive())
                assertTrue(calls.call.sent.tryReceive().isFailure, "the call never runs")
            }
        }
    }

    test("voice.cancel stops the stream's voice request by its id, and only that stream's") {
        with(testScope) {
            val started = CompletableDeferred<Unit>()
            withVoice(VoiceProviders(transcriber = Transcriber { started.complete(Unit); awaitCancellation() })) { voice ->
                val audio = TranscribeParams("AAAA")
                val transcribing = async { voice.invoke(VoiceOperations.Transcribe, audio, request = "r1") }
                started.await()
                assertEquals(WireErrorCode.Conflict, (voice.invoke(VoiceOperations.Transcribe, audio, request = "r1") as Outcome.Failed).error.code)

                voice.call(VoiceOperations.Cancel, CancelVoiceParams("r2"))
                assertIs<Outcome.Ok<*>>(voice.invoke(VoiceOperations.Cancel, CancelVoiceParams("r1"), stream = "b"))
                runCurrent()
                assertTrue(transcribing.isActive)

                voice.call(VoiceOperations.Cancel, CancelVoiceParams("r1"))
                assertEquals(WireErrorCode.Conflict, (transcribing.await() as Outcome.Failed).error.code)
            }
        }
    }
    test("cancelling before registration fences a delayed voice request on that stream") {
        with(testScope) {
            var starts = 0
            withVoice(VoiceProviders(transcriber = Transcriber { starts++; "heard" })) { voice ->
                voice.call(VoiceOperations.Cancel, CancelVoiceParams("early"))
                repeat(2) {
                    assertEquals(WireErrorCode.Conflict,
                        (voice.invoke(VoiceOperations.Transcribe, TranscribeParams("AAAA"), request = "early") as Outcome.Failed).error.code)
                }
                assertEquals(0, starts)
                val other = voice.operations.events(emptySet(), phone, "b").let { (it as Outcome.Ok).value.produceIn(this) }
                runCurrent()
                assertIs<Outcome.Ok<*>>(voice.invoke(VoiceOperations.Transcribe, TranscribeParams("AAAA"), stream = "b", request = "early"))
                assertEquals(1, starts, "another stream's request id is independent")
                other.cancel()
            }
        }
    }

    test("oversized voice ids are refused before dispatch or cancellation retention") {
        with(testScope) {
            var starts = 0
            withVoice(VoiceProviders(transcriber = Transcriber { starts++; "heard" })) { voice ->
                val boundary = "x".repeat(256)
                voice.call(VoiceOperations.Cancel, CancelVoiceParams(boundary))
                for (stream in listOf("a", null)) {
                    repeat(257) { index ->
                        val oversized = "$boundary-$index"
                        assertEquals(WireErrorCode.InvalidParams,
                            (voice.invoke(VoiceOperations.Cancel, CancelVoiceParams(oversized), stream) as Outcome.Failed).error.code)
                        for (operation in listOf(VoiceOperations.Transcribe, VoiceOperations.Synthesize)) {
                            val params = if (operation == VoiceOperations.Transcribe) ProtocolJson.encodeToJsonElement(TranscribeParams.serializer(), TranscribeParams("AAAA"))
                                else ProtocolJson.encodeToJsonElement(SynthesizeParams.serializer(), SynthesizeParams("hello"))
                            assertEquals(WireErrorCode.InvalidParams,
                                (voice.operations.invoke(operation.name, params, phone, stream, oversized) as Outcome.Failed).error.code)
                        }
                    }
                }
                assertEquals(0, starts)
                assertEquals(WireErrorCode.Conflict,
                    (voice.invoke(VoiceOperations.Transcribe, TranscribeParams("AAAA"), request = boundary) as Outcome.Failed).error.code,
                    "rejected cancellations did not evict the valid tombstone")
                assertIs<Outcome.Ok<*>>(voice.invoke(VoiceOperations.Transcribe, TranscribeParams("AAAA"), request = "y".repeat(256)))
                assertEquals(1, starts)
            }
        }
    }

    test("cancellation tombstones have a bounded per-stream lifetime") {
        with(testScope) {
            var starts = 0
            withVoice(VoiceProviders(transcriber = Transcriber { starts++; "heard" })) { voice ->
                repeat(257) { voice.call(VoiceOperations.Cancel, CancelVoiceParams("cancel-$it")) }
                assertIs<Outcome.Ok<*>>(voice.invoke(VoiceOperations.Transcribe, TranscribeParams("AAAA"), request = "cancel-0"))
                assertEquals(WireErrorCode.Conflict,
                    (voice.invoke(VoiceOperations.Transcribe, TranscribeParams("AAAA"), request = "cancel-256") as Outcome.Failed).error.code)
                assertEquals(1, starts)
            }
        }
    }

    test("voice request ids over 256 characters are rejected on requests and cancellations, and never retained") {
        with(testScope) {
            var starts = 0
            withVoice(VoiceProviders(transcriber = Transcriber { starts++; "heard" })) { voice ->
                val long = "x".repeat(257)
                val audio = TranscribeParams("AAAA")
                assertEquals(WireErrorCode.InvalidParams, (voice.invoke(VoiceOperations.Transcribe, audio, request = long) as Outcome.Failed).error.code)
                assertEquals(WireErrorCode.InvalidParams, (voice.invoke(VoiceOperations.Cancel, CancelVoiceParams(long)) as Outcome.Failed).error.code)
                assertEquals(0, starts)
                val limit = "y".repeat(256)
                voice.call(VoiceOperations.Cancel, CancelVoiceParams(limit))
                assertEquals(WireErrorCode.Conflict, (voice.invoke(VoiceOperations.Transcribe, audio, request = limit) as Outcome.Failed).error.code)
                assertEquals(0, starts)
                assertIs<Outcome.Ok<*>>(voice.invoke(VoiceOperations.Transcribe, audio, request = "x".repeat(256)))
                assertEquals(1, starts)
            }
        }
    }

}
