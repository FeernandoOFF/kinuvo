package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.rpc.serverRoutes
import kinuvo.server.plugin.Audio
import kinuvo.server.plugin.AudioFormat
import kinuvo.server.plugin.VoiceProviders
import kinuvo.server.devices.*
import kinuvo.server.voice.*
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.io.encoding.Base64
import kotlin.test.*

val VoiceRpcTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("cancelling client voice calls stops providers and releases a full request quota", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val entered = Channel<String>(Channel.UNLIMITED)
            val stopped = Channel<String>(Channel.UNLIMITED)
            suspend fun provider(part: String): Nothing {
                entered.send(part)
                try { awaitCancellation() } finally { stopped.trySend(part) }
            }
            val voice = VoiceProviders(transcriber = { provider("transcription") }, synthesizer = { provider("synthesis") })
            val requests = Channel<Frame>(Channel.UNLIMITED)
            val responses = Channel<Frame>(Channel.UNLIMITED)
            val serverConnection = object : FrameConnection {
                override val incoming = requests.receiveAsFlow()
                override suspend fun send(frame: Frame) { responses.send(frame) }
                override suspend fun close() { requests.close(); responses.close() }
            }
            val clientConnection = object : FrameConnection {
                override val incoming = responses.receiveAsFlow()
                override suspend fun send(frame: Frame) { requests.send(frame) }
                override suspend fun close() { requests.close(); responses.close() }
            }
            val peers = object : PeerRegistry {
                override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
                override fun management(token: String) = false
                override fun toolDevices() = emptyList<ToolDevice>()
                override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "test"
            }
            val server = ServerRuntime(RuntimeFixture(voice = voice).runtime(), peers, serverRoutes(), security = ConnectionSecurity(concurrentRequests = 1), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
            val client = KinuvoClient("local:test", "test", connection = { clientConnection })
            server.start()
            val serving = launch { server.serve(serverConnection) }
            try {
                client.connect()
                repeat(12) { turn ->
                    val part = if (turn % 2 == 0) "transcription" else "synthesis"
                    val call = launch {
                        if (turn % 2 == 0) client.call(VoiceOperations.Transcribe, TranscribeParams("AA=="))
                        else client.call(VoiceOperations.Synthesize, SynthesizeParams("hello"))
                    }
                    assertEquals(part, entered.receive())
                    call.cancelAndJoin()
                    assertEquals(part, stopped.receive())
                    client.call(DeviceOperations.Presence, PresenceParams(true))
                }
            } finally { client.close(); server.close(); serving.cancelAndJoin() }
        }
    }

    test("paired non management devices can use advertised voice parts", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val wav = "RIFF".encodeToByteArray() + ByteArray(4) + "WAVE".encodeToByteArray() + ByteArray(34)
            var transcriptions = 0
            var syntheses = 0
            val voice = VoiceProviders(transcriber = {
                transcriptions++
                assertContentEquals(wav, it.bytes)
                "Hello"
            }, synthesizer = {
                require(it.isNotBlank()) { "Nothing to say" }
                syntheses++
                assertEquals("Reply", it)
                Audio(wav, AudioFormat.Wav)
            })
            val requests = Channel<Frame>(Channel.UNLIMITED)
            val responses = Channel<Frame>(Channel.UNLIMITED)
            val connection = object : FrameConnection {
                override val incoming = requests.receiveAsFlow()
                override suspend fun send(frame: Frame) { responses.send(frame) }
                override suspend fun close() { requests.close(); responses.close() }
            }
            val peers = object : PeerRegistry {
                override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
                override fun management(token: String) = false
                override fun toolDevices() = emptyList<ToolDevice>()
                override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "test"
            }
            val server = ServerRuntime(RuntimeFixture(voice = voice).runtime(), peers, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
            var id = 0
            suspend fun <P, R> call(method: RequestType<P, R>, params: P): Frame.Response {
                val requestId = (++id).toString()
                requests.send(Frame.Request(requestId, method.name, ProtocolJson.encodeToJsonElement(method.params, params)))
                while (true) {
                    val frame = responses.receive()
                    if (frame is Frame.Response && frame.id == requestId) return frame
                }
            }
            server.start()
            val serving = launch { server.serve(connection) }
            try {
                val connected = call(Api.Connect, ConnectParams("test"))
                assertTrue(connected.ok)
                assertEquals(VoiceSetup(transcriber = true, synthesizer = true), ProtocolJson.decodeFromJsonElement(Api.Connect.result, connected.payload).capabilities.voice)
                val transcript = call(VoiceOperations.Transcribe, TranscribeParams(Base64.encode(wav)))
                assertTrue(transcript.ok)
                assertEquals("Hello", ProtocolJson.decodeFromJsonElement(VoiceOperations.Transcribe.result, transcript.payload))
                val speech = call(VoiceOperations.Synthesize, SynthesizeParams("Reply"))
                assertTrue(speech.ok)
                assertContentEquals(wav, Base64.decode(ProtocolJson.decodeFromJsonElement(VoiceOperations.Synthesize.result, speech.payload).base64))
                assertEquals(WireError(WireErrorCode.InvalidParams, "Recording is too large"), call(VoiceOperations.Transcribe, TranscribeParams("x".repeat((MAX_RECORDING_BYTES + 2) / 3 * 4 + 1))).error)
                assertEquals(WireErrorCode.InvalidParams, call(VoiceOperations.Transcribe, TranscribeParams("invalid-base64")).error?.code)
                assertEquals(WireError(WireErrorCode.InvalidParams, "Nothing to say"), call(VoiceOperations.Synthesize, SynthesizeParams(" ")).error)
                assertEquals(1, transcriptions)
                assertEquals(1, syntheses)
            } finally { server.close(); serving.cancelAndJoin() }
        }
    }
}
