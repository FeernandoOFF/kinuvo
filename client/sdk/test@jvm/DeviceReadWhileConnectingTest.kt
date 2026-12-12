package kinuvo.client

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.test.*

val DeviceReadWhileConnectingTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a read that arrives before the connect answer is answered once connected") {
        val responses = Channel<Frame>(Channel.UNLIMITED)
        val answers = Channel<Frame.Response>(Channel.UNLIMITED)
        val connected = ProtocolJson.encodeToJsonElement(ConnectResult.serializer(), ConnectResult("t", "Test", capabilities = ServerCapabilities("s"), management = false))
        val read = Frame.Request("read", DeviceOperations.Read.name, ProtocolJson.encodeToJsonElement(DeviceOperations.Read.params, DeviceToolRequest(DeviceToolKind.Contacts, query = "Ada")))
        val connection = object : FrameConnection {
            override val incoming = responses.receiveAsFlow()
            override suspend fun send(frame: Frame) {
                when {
                    frame is Frame.Response -> answers.send(frame)
                    frame is Frame.Request && frame.method == Api.Connect.name -> {
                        responses.send(read)
                        delay(300)
                        responses.send(Frame.Response(frame.id, true, connected))
                    }
                    frame is Frame.Request -> responses.send(Frame.Response(frame.id, true, ProtocolJson.parseToJsonElement("{}")))
                }
            }
            override suspend fun close() { responses.close() }
        }
        val client = KinuvoClient("local:read", "Device", token = "t", deviceTools = { setOf(DeviceToolKind.Contacts) },
            deviceRead = { DeviceToolResult(DeviceToolStatus.Ready) }, connection = { connection })
        try {
            withTimeout(10_000) {
                client.connect()
                val answer = answers.receive()
                assertEquals("read", answer.id)
                assertEquals(DeviceToolStatus.Ready, ProtocolJson.decodeFromJsonElement(DeviceOperations.Read.reply, answer.payload).status)
            }
        } finally { client.close() }
    }
}
