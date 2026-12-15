package kinuvo.server

import kinuvo.protocol.connection.ConnectionOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.Frame
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.connection.ConnectParams
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolResult
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.protocol.device.DeviceToolsParams
import kinuvo.protocol.device.ToolDevice
import kinuvo.protocol.FrameConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunId
import kinuvo.protocol.tool.ToolNames
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.plugin.RunContext
import kinuvo.server.rpc.serverRoutes
import kinuvo.sources.Sources
import kinuvo.sources.system
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class Link(val name: String, val status: DeviceToolStatus) {
    val requests = Channel<Frame>(Channel.UNLIMITED)
    val sent = Channel<Frame>(Channel.UNLIMITED)
    val connection = object : FrameConnection {
        override val incoming = requests.receiveAsFlow()
        override suspend fun send(frame: Frame) {
            if (frame is Frame.Request && frame.method == DeviceOperations.Read.name)
                requests.send(Frame.Response(frame.id, true, ProtocolJson.encodeToJsonElement(DeviceToolResult.serializer(), DeviceToolResult(status))))
            else sent.send(frame)
        }
        override suspend fun close() { requests.close(); sent.close() }
    }

    suspend fun connect(tools: Set<DeviceToolKind>) {
        requests.send(Frame.Request("connect-$name", ConnectionOperations.Connect.name, ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("phone", token = "token", deviceTools = tools))))
        val answer = sent.receiveAsFlow().first { it is Frame.Response && it.id == "connect-$name" } as Frame.Response
        assertTrue(answer.ok)
    }
}

val DeviceReconnectTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a replaced connection updating its tools cannot take the Device back") {
        val device = ToolDevice("phone", "iPhone", setOf(DeviceToolKind.Contacts))
        val updating = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val peers = object : PeerRegistry {
            override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun toolDevices() = listOf(device)
            override suspend fun setTools(token: String, tools: Set<DeviceToolKind>): String {
                if (DeviceToolKind.Sleep in tools) { updating.complete(Unit); release.await() }
                return device.id
            }
        }
        val fixture = RuntimeFixture(sources = Sources.system())
        val harness = fixture.runtime()
        val runtime = ServerRuntime(harness, peers, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
        val agent = fixture.agent.copy(config = fixture.agent.config.copy(tools = listOf(ToolNames.DEVICE_TOOLS)))
        val session = harness.newSession(agent)
        harness.log.publish(agent.id, session.id, AgentEvent.RunStarted(RunId("run")))
        harness.devices.paired = { listOf(device) }
        val tool = harness.devices.prepare(RunContext(agent, session.id), activate = true).tools.single { it.descriptor.name == "contacts_lookup" }
        val stale = Link("stale", DeviceToolStatus.Unsupported)
        val current = Link("current", DeviceToolStatus.Ready)
        val servingStale = launch { runtime.serve(stale.connection) }
        val servingCurrent = launch { runtime.serve(current.connection) }
        try {
            withTimeout(10_000) {
                stale.connect(device.tools)
                stale.requests.send(Frame.Request("tools", DeviceOperations.Tools.name,
                    ProtocolJson.encodeToJsonElement(DeviceToolsParams.serializer(), DeviceToolsParams(setOf(DeviceToolKind.Contacts, DeviceToolKind.Sleep)))))
                updating.await()
                current.connect(device.tools)
                release.complete(Unit)
                var status: DeviceToolStatus
                do {
                    yield()
                    status = ProtocolJson.decodeFromString(DeviceToolResult.serializer(), async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }.await()).status
                } while (status != DeviceToolStatus.Ready)
                assertEquals(DeviceToolStatus.Ready, status)
            }
        } finally { servingStale.cancelAndJoin(); servingCurrent.cancelAndJoin(); runtime.close() }
    }
}
