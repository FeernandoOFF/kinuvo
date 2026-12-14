package kinuvo.client

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.agent.AgentOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.*
import kinuvo.protocol.runtime.*
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.connection.ConnectResult
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.OperationDescriptor
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.knowledge.NoteRef
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

private class ErrorCodesTestFixture {
    fun client(error: WireError?, connectError: WireError? = null): KinuvoClient {
        val runtime = object : OperationRuntime, BootstrapRuntime {
            override val epoch = "test"
            override val catalog get() = emptyList<OperationDescriptor>()
            override suspend fun capabilities(credential: Credential) = setOf(Capability.Device, Capability.Management)
            override suspend fun bootstrap(params: BootstrapParams, credential: Credential?, peer: String?): Outcome<BootstrapResult> =
                connectError?.let { Outcome.Failed(it) } ?: Outcome.Ok(BootstrapResult("token", ConnectionDescription(
                    operations = catalog, events = emptyList(), granted = setOf(Capability.Device, Capability.Management),
                    serverName = "Server", capabilities = ServerCapabilities("server"))))
            override suspend fun describe(credential: Credential, catalogMajor: Int): Outcome<ConnectionDescription> = error("Unused in test")
            override suspend fun invoke(operation: String, params: JsonElement, credential: Credential): Outcome<JsonElement> =
                if (operation == DeviceOperations.Presence.name || operation == DeviceOperations.Tools.name)
                    Outcome.Ok(ProtocolJson.encodeToJsonElement(Unit.serializer(), Unit))
                else Outcome.Failed(error ?: WireError(WireErrorCode.Internal, "Unknown error"))
            override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> = error("Unused in test")
            override suspend fun awaitInvalid(credential: Credential): Nothing = awaitCancellation()
        }
        return KinuvoClient("local:codes", "Device", token = "saved", transport = DirectTransport(runtime, "saved", backgroundScoped = true))
    }

    private fun missingWireError(): KinuvoClient {
        val responses = Channel<Frame>(Channel.UNLIMITED)
        val connection = object : FrameConnection {
            override val incoming = responses.receiveAsFlow()
            override suspend fun send(frame: Frame) {
                val request = frame as Frame.Request
                val response = when (request.method) {
                    Api.Connect.name -> Frame.Response(request.id, true, ProtocolJson.encodeToJsonElement(Api.Connect.result,
                        ConnectResult("token", "Server", capabilities = ServerCapabilities("server"), management = true)))
                    DeviceOperations.Presence.name -> Frame.Response(request.id, true, ProtocolJson.encodeToJsonElement(Unit.serializer(), Unit))
                    else -> Frame.Response(request.id, false)
                }
                responses.send(response)
            }
            override suspend fun close() { responses.close() }
        }
        return KinuvoClient("local:malformed-error", "Device", token = "saved", connection = { connection })
    }

    fun failure(error: WireError?): KinuvoException = runBlocking {
        val client = if (error == null) missingWireError() else client(error)
        try {
            withTimeout(5_000) {
                client.connect()
                assertFailsWith<KinuvoException> { client.call(AgentOperations.List, Unit) }
            }
        } finally { client.close() }
    }
}

val ErrorCodesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ErrorCodesTestFixture() } asContextForEach {
        test("codes become typed exceptions") {
            with(it) {
                assertIs<KinuvoException.InvalidParams>(failure(WireError(WireErrorCode.InvalidParams, "Bad")))
                assertIs<KinuvoException.NotFound>(failure(WireError(WireErrorCode.NotFound, "No agent 'x'")))
                assertIs<KinuvoException.Conflict>(failure(WireError(WireErrorCode.Conflict, "Connection has live Sessions")))
                assertIs<KinuvoException.Unavailable>(failure(WireError(WireErrorCode.Unavailable, "Offline")))
                val data = JsonPrimitive("main")
                val missing = failure(WireError(WireErrorCode.NotFound, "No agent 'x'", data))
                assertEquals(WireErrorCode.NotFound, missing.code)
                assertEquals("No agent 'x'", missing.message)
                assertEquals(data, missing.data)
            }
        }

        test("management refusals are worded by the client") {
            with(it) {
                val data = buildJsonObject { put("reason", WireErrorReason.Management) }
                val forbidden = failure(WireError(WireErrorCode.Forbidden, "Something the Server worded", data))
                assertIs<KinuvoException.Forbidden>(forbidden)
                assertTrue(forbidden.management)
                assertEquals(ManagementAccessMessage, forbidden.message)
                assertEquals(ManagementAccessMessage, forbidden.userMessage)
                assertEquals(data, forbidden.data)
            }
        }

        test("other refusals show the servers message") {
            with(it) {
                val forbidden = failure(WireError(WireErrorCode.Forbidden, "Agent is not exposed"))
                assertIs<KinuvoException.Forbidden>(forbidden)
                assertFalse(forbidden.management)
                assertEquals("Agent is not exposed", forbidden.message)
                assertEquals("Agent is not exposed", assertIs<KinuvoException.Forbidden>(failure(WireError(WireErrorCode.Forbidden, "Agent is not exposed", buildJsonObject { put("reason", "other") }))).message)
            }
        }

        test("request returns errors as values") {
            with(it) {
                val client = client(WireError(WireErrorCode.NotFound, "No agent 'x'"))
                try {
                    withTimeout(5_000) {
                        client.connect()
                        assertEquals(KinuvoError.NotFound("No agent 'x'"), client.request(AgentOperations.List, Unit).leftOrNull())
                    }
                } finally { client.close() }
                val note = client(WireError(WireErrorCode.NotFound, "No note 'x'"))
                try {
                    withTimeout(5_000) {
                        note.connect()
                        assertEquals(KinuvoError.NotFound("No note 'x'"), note.request(KnowledgeOperations.GetNote, NoteRef("x")).leftOrNull())
                    }
                } finally { note.close() }
                val management = client(WireError(WireErrorCode.Forbidden, "Nope", buildJsonObject { put("reason", WireErrorReason.Management) }))
                try {
                    withTimeout(5_000) {
                        management.connect()
                        val error = assertIs<KinuvoError.Forbidden>(management.request(AgentOperations.List, Unit).leftOrNull())
                        assertTrue(error.management)
                        assertEquals(ManagementAccessMessage, error.message)
                    }
                } finally { management.close() }
                val closed = client(null)
                closed.close()
                assertIs<KinuvoError.Disconnected>(closed.request(AgentOperations.List, Unit).leftOrNull())
            }
        }

        test("unknown codes are generic server errors") {
            with(it) {
                val unknown = failure(WireError("from_the_future", "Newer failure"))
                assertIs<KinuvoException.Server>(unknown)
                assertEquals("from_the_future", unknown.code)
                assertEquals("Newer failure", unknown.message)
                assertEquals(WireErrorCode.Internal, assertIs<KinuvoException.Server>(failure(null)).code)
            }
        }

        test("connect keeps authentication and protocol failures") {
            with(it) {
                val rejected = client(null, WireError(WireErrorCode.Forbidden, "This device was unpaired"))
                try { assertEquals("This device was unpaired", assertFailsWith<AuthException> { withTimeout(5_000) { rejected.connect() } }.message) }
                finally { rejected.close() }
                val mismatch = client(null, WireError(WireErrorCode.ProtocolMismatch, ProtocolVersion.Mismatch))
                try { assertFailsWith<ProtocolMismatchException> { withTimeout(5_000) { mismatch.connect() } } }
                finally { mismatch.close() }
            }
        }
    }
}
