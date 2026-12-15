package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.server.rpc.serverRoutes
import kinuvo.server.devices.*
import kinuvo.protocol.*
import kinuvo.protocol.computer.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.screen.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kinuvo.sources.Sources
import kinuvo.sources.system
import kotlin.test.*

val FrameDeliveryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("valid screen acks do not consume the request allowance") {
        val requests = Channel<Frame>(Channel.UNLIMITED)
        val responses = Channel<Frame.Response>(Channel.UNLIMITED)
        val frames = Channel<ScreenFrame>(Channel.UNLIMITED)
        val closed = CompletableDeferred<Unit>()
        val auth = object : PeerRegistry {
            override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun toolDevices() = listOf(ToolDevice("source", "Computer", setOf(DeviceToolKind.Computer)))
            override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "viewer"
        }
        val harness = RuntimeFixture(sources = Sources.system()).runtime()
        val runtime = ServerRuntime(harness, auth, serverRoutes(), security = ConnectionSecurity(messagesPerMinute = 2, screenAcksPerMinute = 3), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
        harness.computers.connect("source") { ComputerResult(DeviceToolStatus.Ready,
            screen = ComputerScreen("capture", 10, 10, screenshot = "image")) }
        val connection = object : FrameConnection {
            override val incoming = requests.receiveAsFlow()
            override suspend fun send(frame: Frame) {
                when (frame) {
                    is Frame.Response -> responses.send(frame)
                    is Frame.Event -> if (frame.event == ScreenOperations.ScreenFrame.name)
                        frames.send(ProtocolJson.decodeFromJsonElement(ScreenFrame.serializer(), frame.payload))
                    else -> Unit
                }
            }
            override suspend fun close() { requests.close(); closed.complete(Unit) }
        }
        val serving = launch { runtime.serve(connection) }
        try {
            withTimeout(10_000) {
                requests.send(Frame.Request("connect", ConnectionOperations.Connect.name,
                    ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("viewer", token = "token"))))
                val connected = responses.receive()
                assertTrue(connected.ok)
                assertEquals("viewer", ProtocolJson.decodeFromJsonElement(ConnectResult.serializer(), connected.payload).deviceId)
                requests.send(Frame.Request("watch", ScreenOperations.Watch.name,
                    ProtocolJson.encodeToJsonElement(ScreenWatch.serializer(), ScreenWatch(ScreenRef("computer", "source")))))
                assertTrue(responses.receive().ok)
                repeat(3) { index ->
                    val frame = frames.receive()
                    requests.send(Frame.Request("ack$index", ScreenOperations.Ack.name,
                        ProtocolJson.encodeToJsonElement(ScreenFrameAck.serializer(), ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence))))
                    assertTrue(responses.receive().ok)
                    assertFalse(closed.isCompleted)
                }
                val frame = frames.receive()
                requests.send(Frame.Request("excess", ScreenOperations.Ack.name,
                    ProtocolJson.encodeToJsonElement(ScreenFrameAck.serializer(), ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence))))
                closed.await()
            }
        } finally { serving.cancelAndJoin(); runtime.close() }
    }

    test("incompatible protocols are rejected before authentication") {
        for (params in listOf("""{"device":"legacy"}""", """{"device":"previous","protocolVersion":${ProtocolVersion.Current - 1}}""", """{"device":"future","protocolVersion":${ProtocolVersion.Current + 1}}""")) {
            val requests = Channel<Frame>(Channel.UNLIMITED)
            val response = CompletableDeferred<Frame.Response>()
            var authenticated = false
            val auth = object : PeerRegistry {
                override suspend fun authenticate(device: String, token: String?, pairingCode: String?): String? { authenticated = true; return null }
                override fun toolDevices() = emptyList<ToolDevice>()
                override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
            }
            val runtime = ServerRuntime(RuntimeFixture().runtime(), auth, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
            val connection = object : FrameConnection {
                override val incoming = requests.receiveAsFlow()
                override suspend fun send(frame: Frame) { response.complete(frame as Frame.Response) }
                override suspend fun close() { requests.close() }
            }
            val serving = launch { runtime.serve(connection) }
            try {
                requests.send(Frame.Request("connect", ConnectionOperations.Connect.name, ProtocolJson.parseToJsonElement(params)))
                val rejected = withTimeout(5_000) { response.await() }
                assertFalse(rejected.ok)
                assertEquals(ConnectError.ProtocolMismatch.toWireError(), rejected.error)
                assertEquals(ProtocolRange(ProtocolVersion.Minimum, ProtocolVersion.Current), ProtocolJson.decodeFromJsonElement(ProtocolRange.serializer(), rejected.error!!.data!!))
                assertFalse(authenticated)
            } finally { serving.cancelAndJoin(); runtime.close() }
        }
    }

    test("a newer device speaks the newest version both speak") {
        val requests = Channel<Frame>(Channel.UNLIMITED)
        val response = CompletableDeferred<Frame.Response>()
        val auth = object : PeerRegistry {
            override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun toolDevices() = emptyList<ToolDevice>()
            override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
        }
        val runtime = ServerRuntime(RuntimeFixture().runtime(), auth, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
        val connection = object : FrameConnection {
            override val incoming = requests.receiveAsFlow()
            override suspend fun send(frame: Frame) { if (frame is Frame.Response) response.complete(frame) }
            override suspend fun close() { requests.close() }
        }
        val serving = launch { runtime.serve(connection) }
        try {
            val params = """{"device":"future","token":"t","protocolVersion":${ProtocolVersion.Current + 1},"minProtocolVersion":${ProtocolVersion.Current},"deviceTools":["Contacts","FutureTool"]}"""
            requests.send(Frame.Request("connect", ConnectionOperations.Connect.name, ProtocolJson.parseToJsonElement(params)))
            val accepted = withTimeout(5_000) { response.await() }
            assertTrue(accepted.ok, accepted.error?.message)
            assertEquals(ProtocolVersion.Current, ProtocolJson.decodeFromJsonElement(ConnectResult.serializer(), accepted.payload).protocolVersion)
        } finally { serving.cancelAndJoin(); runtime.close() }
    }

    test("failed writer closes connection even when incoming remains open") {
        val requests = Channel<Frame>(Channel.UNLIMITED)
        val closed = CompletableDeferred<Unit>()
        val auth = object : PeerRegistry {
            override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun toolDevices() = emptyList<ToolDevice>()
            override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
        }
        val runtime = ServerRuntime(RuntimeFixture().runtime(), auth, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
        val connection = object : FrameConnection {
            override val incoming = requests.receiveAsFlow()
            override suspend fun send(frame: Frame) { error("Socket write failed") }
            override suspend fun close() { requests.close(); closed.complete(Unit) }
        }
        val serving = launch { runtime.serve(connection) }
        try {
            requests.send(Frame.Request("connect", ConnectionOperations.Connect.name,
                ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("device", token = "token"))))
            withTimeout(5_000) { closed.await(); serving.join() }
            assertTrue(closed.isCompleted)
        } finally { serving.cancelAndJoin(); runtime.close() }
    }
}
