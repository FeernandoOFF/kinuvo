package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.devices.*
import kinuvo.testing.harness.*

import kinuvo.server.plugin.RunContext
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.io.files.Path
import kotlinx.serialization.json.*
import kotlin.test.*

private class DeviceToolsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("device-tools").toFile()
    val harness = JvmAgentRuntime(home = Path(home.path), modelFactory = { scriptedModel { _, _ -> kotlinx.coroutines.flow.emptyFlow() } })
    val device = ToolDevice("phone", "iPhone", setOf(DeviceToolKind.Contacts))
    val events = Channel<AgentEvent>(Channel.UNLIMITED)

    suspend fun tool(): kinuvo.server.plugin.Tool {
        val agent = harness.store.agents().single()
        val session = harness.newSession(agent)
        harness.log.onEvent { _, _, event -> events.trySend(event) }
        harness.log.publish(agent.id, session.id, AgentEvent.RunStarted(RunId("run")))
        harness.devices.paired = { listOf(device) }
        return harness.devices.prepare(RunContext(agent, session.id), activate = true).tools.single { it.descriptor.name == "contacts_lookup" }
    }

    suspend fun waiting(): PendingInteraction.Questions {
        while (true) { events.receive().questions?.let { return it } }
    }
}

val DeviceToolsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DeviceToolsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("waits until the phone opens and returns provenance") {
            with(it) {
                withTimeout(5_000) {
                    val tool = tool()
                    val result = async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
                    assertEquals("call", waiting().toolCallId.value)
                    harness.devices.connect(device.id, device.tools, true) { DeviceToolResult(DeviceToolStatus.Ready, buildJsonObject { put("contacts", JsonArray(emptyList())) }) }
                    val read = ProtocolJson.decodeFromString(DeviceToolResult.serializer(), result.await())
                    assertEquals(DeviceToolStatus.Ready, read.status)
                    assertEquals("phone", read.deviceId)
                    assertEquals("iPhone", read.deviceName)
                    assertNotNull(read.readAt)
                }
            }
        }

        test("skip and cancellation clear the waiting form") {
            with(it) {
                withTimeout(5_000) {
                    val tool = tool()
                    val first = async { tool.execute(buildJsonObject { put("query", "Ada") }, "first") }
                    val pending = waiting()
                    assertTrue(harness.questions.respond(pending.id, null))
                    assertEquals(DeviceToolStatus.Skipped, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), first.await()).status)
                    assertFalse(harness.questions.respond(pending.id, null))
                    val second = async { tool.execute(buildJsonObject { put("query", "Ada") }, "second") }
                    val stopped = waiting()
                    second.cancelAndJoin()
                    assertFalse(harness.questions.respond(stopped.id, null))
                }
            }
        }

        test("tool disabled while waiting does not read") {
            with(it) {
                withTimeout(5_000) {
                    val tool = tool()
                    val result = async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
                    waiting()
                    harness.devices.paired = { listOf(device.copy(tools = emptySet())) }
                    harness.devices.connect(device.id, emptySet(), true) { error("Must not read") }
                    assertEquals(DeviceToolStatus.Denied, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), result.await()).status)
                }
            }
        }

        test("background devices wait and ambiguous devices need an explicit choice") {
            with(it) {
                withTimeout(5_000) {
                    val tool = tool()
                    harness.devices.connect(device.id, device.tools, false) { error("Background read") }
                    val result = async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
                    harness.questions.respond(waiting().id, null)
                    result.await()
                    harness.devices.paired = { listOf(device, device.copy(id = "other")) }
                    assertFailsWith<IllegalArgumentException> { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
                }
            }
        }

        test("check again retries a stalled foreground read") {
            with(it) {
                withTimeout(5_000) {
                    val tool = tool()
                    var reads = 0
                    harness.devices.connect(device.id, device.tools, true) {
                        reads++
                        DeviceToolResult(if (reads == 1) DeviceToolStatus.Unavailable else DeviceToolStatus.Ready)
                    }
                    val result = async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
                    harness.questions.respond(waiting().id, emptyMap())
                    assertEquals(DeviceToolStatus.Ready, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), result.await()).status)
                    assertEquals(2, reads)
                }
            }
        }

        test("a refresh during an unavailable read still lets the read retry") {
            with(it) {
                withTimeout(5_000) {
                    val tool = tool()
                    var reads = 0
                    lateinit var read: suspend (DeviceToolRequest) -> DeviceToolResult
                    read = {
                        if (++reads == 1) {
                            harness.devices.connect(device.id, device.tools, true, read)
                            DeviceToolResult(DeviceToolStatus.Unavailable)
                        } else DeviceToolResult(DeviceToolStatus.Ready)
                    }
                    harness.devices.connect(device.id, device.tools, true, read)
                    val result = async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
                    assertEquals(DeviceToolStatus.Ready, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), result.await()).status)
                    assertEquals(2, reads)
                }
            }
        }

        test("an old socket cannot remove the new connection") {
            with(it) {
                val tool = tool()
                val old: suspend (DeviceToolRequest) -> DeviceToolResult = { error("Old connection") }
                harness.devices.connect(device.id, device.tools, true, old)
                harness.devices.connect(device.id, device.tools, true) { DeviceToolResult(DeviceToolStatus.Ready) }
                harness.devices.disconnect(device.id, old)
                assertEquals(DeviceToolStatus.Ready, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), tool.execute(buildJsonObject { put("query", "Ada") }, "call")).status)
            }
        }

        test("disconnect during a native read waits and resumes on the new socket") {
            with(it) {
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                var token: String? = null
                val client = kinuvo.client.KinuvoClient("ws://127.0.0.1:$port/ws", "iPhone", pairingCode = server.auth.currentPairingCode(),
                    onToken = { token = it }, deviceTools = { device.tools }, deviceRead = {
                        started.complete(Unit)
                        try { awaitCancellation() } finally { cancelled.complete(Unit) }
                    })
                var replacement: kinuvo.client.KinuvoClient? = null
                try {
                    withTimeout(10_000) {
                        client.connect()
                        val agent = harness.store.agents().single()
                        val session = harness.newSession(agent)
                        harness.log.onEvent { _, _, event -> events.trySend(event) }
                        val tool = harness.devices.prepare(RunContext(agent, session.id), activate = true).tools.single { it.descriptor.name == "contacts_lookup" }
                        val result = async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
                        started.await()
                        client.close()
                        cancelled.await()
                        waiting()
                        val reopened = kinuvo.client.KinuvoClient("ws://127.0.0.1:$port/ws", "renamed phone", token = token,
                            deviceTools = { device.tools }, deviceRead = { DeviceToolResult(DeviceToolStatus.Ready) })
                        replacement = reopened
                        reopened.connect()
                        val read = ProtocolJson.decodeFromString(DeviceToolResult.serializer(), result.await())
                        assertEquals(DeviceToolStatus.Ready, read.status)
                        assertEquals("iPhone", read.deviceName)
                    }
                } finally { client.close(); replacement?.close(); server.stop() }
            }
        }

        test("old socket presence and tools cannot replace the reconnected device") {
            with(it) {
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                var token: String? = null
                val old = kinuvo.client.KinuvoClient("ws://127.0.0.1:$port/ws", "iPhone", pairingCode = server.auth.currentPairingCode(),
                    onToken = { token = it }, deviceTools = { device.tools }, deviceRead = { error("Old socket must not read") })
                var replacement: kinuvo.client.KinuvoClient? = null
                try {
                    withTimeout(10_000) {
                        old.connect()
                        val reopened = kinuvo.client.KinuvoClient("ws://127.0.0.1:$port/ws", "iPhone", token = token,
                            deviceTools = { device.tools }, deviceRead = { DeviceToolResult(DeviceToolStatus.Ready) })
                        replacement = reopened
                        reopened.connect()
                        old.call(DeviceOperations.Presence, PresenceParams(false))
                        old.call(DeviceOperations.Tools, DeviceToolsParams(emptySet()))
                        assertEquals(device.tools, server.auth.toolDevices().single().tools)
                        assertTrue(harness.devices.devices().single().available)
                        old.close()
                        val agent = harness.store.agents().single()
                        val session = harness.newSession(agent)
                        val tool = harness.devices.prepare(RunContext(agent, session.id), activate = true).tools.single { it.descriptor.name == "contacts_lookup" }
                        val result = tool.execute(buildJsonObject { put("query", "Ada") }, "call")
                        assertEquals(DeviceToolStatus.Ready, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), result).status)
                    }
                } finally { old.close(); replacement?.close(); server.stop() }
            }
        }

        test("action connection leaves foreground device tools untouched") {
            with(it) {
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                val client = kinuvo.client.KinuvoClient("ws://127.0.0.1:$port/ws", "iPhone", pairingCode = server.auth.currentPairingCode(),
                    deviceTools = { device.tools }, deviceRead = { DeviceToolResult(DeviceToolStatus.Ready) })
                var action: kinuvo.client.KinuvoClient? = null
                try {
                    withTimeout(10_000) {
                        val connected = client.connect()
                        val temporary = kinuvo.client.KinuvoClient("ws://127.0.0.1:$port/ws", "iPhone", token = connected.token,
                            registerDeviceTools = false, deviceRead = { error("Action connection must not read") })
                        action = temporary
                        temporary.setActive(false)
                        temporary.connect()
                        assertFailsWith<IllegalStateException> { temporary.call(DeviceOperations.Tools, DeviceToolsParams(device.tools)) }
                        assertEquals(device.tools, server.auth.toolDevices().single().tools)
                        assertTrue(harness.devices.devices().single().available)
                        temporary.close()
                        client.call(DeviceOperations.Presence, PresenceParams(false))
                        assertFalse(harness.devices.devices().single().available)
                        client.call(DeviceOperations.Presence, PresenceParams(true))
                        assertEquals(device.tools, server.auth.toolDevices().single().tools)
                        assertTrue(harness.devices.devices().single().available)
                        val agent = harness.store.agents().single()
                        val session = harness.newSession(agent)
                        val tool = harness.devices.prepare(RunContext(agent, session.id), activate = true).tools.single { it.descriptor.name == "contacts_lookup" }
                        val result = tool.execute(buildJsonObject { put("query", "Ada") }, "call")
                        assertEquals(DeviceToolStatus.Ready, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), result).status)
                    }
                } finally { client.close(); action?.close(); server.stop() }
            }
        }

        test("authenticated client answers reverse requests and can disable tools") {
            with(it) {
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                var enabled = setOf(DeviceToolKind.Contacts)
                var token: String? = null
                val client = kinuvo.client.KinuvoClient("ws://127.0.0.1:$port/ws", "iPhone", pairingCode = server.auth.currentPairingCode(),
                    onToken = { token = it }, deviceTools = { enabled }, deviceRead = { DeviceToolResult(DeviceToolStatus.Ready, buildJsonObject { put("query", it.query) }) })
                try {
                    withTimeout(10_000) {
                        client.connect()
                        val agent = harness.store.agents().single()
                        val session = harness.newSession(agent)
                        val tool = harness.devices.prepare(RunContext(agent, session.id), activate = true).tools.single { it.descriptor.name == "contacts_lookup" }
                        val result = ProtocolJson.decodeFromString(DeviceToolResult.serializer(), tool.execute(buildJsonObject { put("query", "Ada") }, "call"))
                        assertEquals("Ada", result.data.getValue("query").jsonPrimitive.content)
                        val before = server.auth.toolDevices().single().id
                        assertNotEquals(server.auth.devices().single().tokenSha256, before)
                        enabled = emptySet()
                        client.updateDeviceTools()
                        assertEquals(emptySet(), server.auth.toolDevices().single().tools)
                        assertEquals(DeviceToolStatus.Unavailable, ProtocolJson.decodeFromString(DeviceToolResult.serializer(), tool.execute(buildJsonObject { put("query", "Ada") }, "call")).status)
                        // Supplied display names cannot replace the paired identity.
                        assertNotNull(server.auth.authenticate("forged name", token, null))
                        assertEquals(before, server.auth.toolDevices().single().id)
                        assertEquals("iPhone", server.auth.toolDevices().single().name)
                    }
                } finally { client.close(); server.stop() }
            }
        }
    }
}
