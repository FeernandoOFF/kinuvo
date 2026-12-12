package kinuvo.server

import kotlinx.serialization.SerializationException
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.execution.RemoteExecutionCall
import kinuvo.server.execution.RemoteLinks
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kinuvo.protocol.secret.BrowseSecretsParams
import kinuvo.protocol.secret.ConnectSecretsParams
import kinuvo.protocol.secret.SecretEntry
import kinuvo.protocol.secret.SecretOperations
import kinuvo.protocol.secret.SecretProviderRef
import kinuvo.protocol.secret.SecretProviderStatus
import kinuvo.protocol.secret.SecretRefusal
import kinuvo.server.plugin.SecretProvider
import kinuvo.server.plugin.SecretProviderRefused
import kinuvo.protocol.knowledge.KnowledgeChangesParams
import kinuvo.protocol.knowledge.KnowledgeChangeRef
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import arrow.core.raise.context.raise
import kinuvo.server.rpc.routes
import kinuvo.server.devices.*
import kinuvo.server.rpc.serverRoutes
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.builtins.serializer
import kotlin.test.*

private sealed class ProbeError(override val code: String, override val message: String) : OperationError {
    data class Missing(val name: String) : ProbeError(WireErrorCode.NotFound, "No probe '$name'")
    companion object : ErrorType<ProbeError>(ProbeError::class, "probe", WireErrorCode.NotFound)
}

private object Probes : OperationFamily<ProbeError>(ProbeError, since = ProtocolVersion.Current) {
    val Find = query("probe.find", String.serializer(), Unit.serializer(), Capability.Management)
}

private class StoredSecretProvider : SecretProvider {
    override val scheme = "pass"
    override val name = "Stored"
    var stored: String? = null
    var statusFails = false
    var failure: Exception? = null
    override suspend fun resolve(uri: String, reason: String) = error("Not used")
    override suspend fun status() = if (statusFails) throw leakyFailure(argument = true) else SecretProviderStatus(scheme, name, connected = stored != null)
    override suspend fun connect(token: String) {
        if (token.isBlank()) throw SecretProviderRefused(SecretRefusal.InvalidToken)
        failure?.let { throw it }
        when (token) {
            "no-cli" -> throw SecretProviderRefused(SecretRefusal.CliMissing)
            "rejected" -> throw SecretProviderRefused(SecretRefusal.TokenRejected)
            SENTINEL -> throw leakyFailure()
        }
        stored = token
    }
    override suspend fun disconnect() { stored = null }
    override suspend fun browse(path: List<String>) = when {
        path == listOf("boom") -> throw leakyFailure()
        stored == null -> throw SecretProviderRefused(SecretRefusal.NotConnected)
        else -> listOf(SecretEntry("Kinuvo"))
    }
}

private class WireErrorsTestFixture {
    suspend fun answers(management: Boolean, routes: Routes = serverRoutes(), link: Boolean = false, fixture: RuntimeFixture = RuntimeFixture(), block: suspend (suspend (RequestType<*, *>, Any?) -> Frame.Response) -> Unit) {
        val requests = Channel<Frame>(Channel.UNLIMITED)
        val responses = Channel<Frame.Response>(Channel.UNLIMITED)
        val auth = object : PeerRegistry {
            override fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun management(token: String) = management
            override fun toolDevices() = emptyList<ToolDevice>()
            override fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
        }
        val links = RemoteLinks()
        val token = if (link) links.grant(ExposureGrant("peer", setOf(AgentId("test")))) else "token"
        val runtime = ServerRuntime(fixture.runtime(), auth, routes, remoteLinks = links)
        val connection = object : FrameConnection {
            override val incoming = requests.receiveAsFlow()
            override suspend fun send(frame: Frame) { if (frame is Frame.Response) responses.send(frame) }
            override suspend fun close() { requests.close() }
        }
        coroutineScope {
            val serving = launch { runtime.serve(connection) }
            try {
                withTimeout(10_000) {
                    requests.send(Frame.Request("connect", Api.Connect.name, ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("device", token = token))))
                    assertTrue(responses.receive().ok)
                    var id = 0
                    block { method, params ->
                        @Suppress("UNCHECKED_CAST") val m = method as RequestType<Any?, *>
                        requests.send(Frame.Request("r${++id}", m.name, ProtocolJson.encodeToJsonElement(m.params, params)))
                        responses.receive()
                    }
                }
            } finally { serving.cancelAndJoin(); runtime.close() }
        }
    }
}

val WireErrorsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { WireErrorsTestFixture() } asContextForEach {
        test("management refusals say why") {
            with(it) {
                answers(management = false) { ask ->
                    val refused = ask(Api.ServerRules, Unit).error
                    assertEquals(WireErrorCode.Forbidden, refused?.code)
                    assertEquals(WireErrorReason.Management, refused?.reason)
                }
            }
        }

        test("raised feature errors keep their code and message") {
            with(it) {
                answers(management = true) { ask ->
                    val missing = ask(Api.Agent, AgentRef(AgentId("nobody"))).error
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), missing)
                    assertNull(missing?.reason)
                    assertEquals(WireError(WireErrorCode.NotFound, "Unknown method nope"), ask(Method("nope", Unit.serializer(), Unit.serializer()), Unit).error)
                }
            }
        }

        test("each credential's access, frame by frame") {
            with(it) {
                val management = WireError(WireErrorCode.Forbidden, MANAGEMENT_REQUIRED, buildJsonObject { put("reason", WireErrorReason.Management) })
                val restricted = WireError(WireErrorCode.Forbidden, "Execution link does not allow this operation")
                val nope = Method("nope", Unit.serializer(), Unit.serializer())
                fun unknown(method: RequestType<*, *>) = WireError(WireErrorCode.NotFound, "Unknown method ${method.name}")
                val presence = PresenceParams(active = true)
                val remote = RemoteExecutionCall()
                answers(management = false) { ask ->
                    assertTrue(ask(Api.Presence, presence).ok)
                    assertTrue(ask(KnowledgeOperations.Changes, KnowledgeChangesParams()).ok)
                    assertEquals(management, ask(KnowledgeOperations.Settings, Unit).error)
                    assertEquals(unknown(Api.RemoteExecution), ask(Api.RemoteExecution, remote).error)
                    assertEquals(management, ask(nope, Unit).error)
                }
                answers(management = true) { ask ->
                    assertTrue(ask(Api.Presence, presence).ok)
                    assertTrue(ask(KnowledgeOperations.Settings, Unit).ok)
                    assertEquals(WireError(WireErrorCode.NotFound, "No change 'missing'"), ask(KnowledgeOperations.Undo, KnowledgeChangeRef("missing")).error)
                    assertEquals(unknown(Api.RemoteExecution), ask(Api.RemoteExecution, remote).error)
                    assertEquals(unknown(nope), ask(nope, Unit).error)
                }
                answers(management = false, link = true) { ask ->
                    assertTrue(ask(Api.Presence, presence).ok)
                    assertTrue(ask(Api.RemoteExecution, remote).ok)
                    assertEquals(restricted, ask(KnowledgeOperations.Changes, KnowledgeChangesParams()).error)
                    assertEquals(restricted, ask(KnowledgeOperations.Settings, Unit).error)
                    assertEquals(restricted, ask(nope, Unit).error)
                }
            }
        }

        test("declared secret errors reach the client with their code and message, and no failure echoes a token") {
            with(it) {
                val provider = StoredSecretProvider()
                val fixture = RuntimeFixture(secrets = Secrets(listOf(provider)))
                val unknown = WireError(WireErrorCode.NotFound, "No secret provider for nope:// references")
                answers(management = true, fixture = fixture) { ask ->
                    assertTrue(ask(SecretOperations.Status, Unit).ok)
                    assertTrue(ask(SecretOperations.Refresh, Unit).ok)
                    assertEquals(unknown, ask(SecretOperations.Connect, ConnectSecretsParams("nope", "tok")).error)
                    assertEquals(unknown, ask(SecretOperations.Disconnect, SecretProviderRef("nope")).error)
                    assertEquals(unknown, ask(SecretOperations.Browse, BrowseSecretsParams("nope")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, SecretRefusal.InvalidToken.text), ask(SecretOperations.Connect, ConnectSecretsParams("pass", " ")).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, SecretRefusal.NotConnected.text), ask(SecretOperations.Browse, BrowseSecretsParams("pass")).error)
                    val noCli = assertNotNull(ask(SecretOperations.Connect, ConnectSecretsParams("pass", "no-cli")).error)
                    assertEquals(WireErrorCode.Unavailable, noCli.code)
                    assertEquals(SecretRefusal.CliMissing.text, noCli.message)
                    val rejected = assertNotNull(ask(SecretOperations.Connect, ConnectSecretsParams("pass", "rejected")).error)
                    assertEquals(WireErrorCode.InvalidParams, rejected.code)
                    assertEquals(SecretRefusal.TokenRejected.text, rejected.message)
                    val broken = ask(SecretOperations.Connect, ConnectSecretsParams("pass", SENTINEL))
                    assertEquals(WireErrorCode.Internal, broken.error?.code)
                    assertTrue(broken.error!!.message.startsWith("The Server failed (trace "))
                    assertFalse(SENTINEL in broken.toString())
                    assertNull(provider.stored)
                    assertTrue(ask(SecretOperations.Connect, ConnectSecretsParams("pass", "good")).ok)
                    assertTrue(ask(SecretOperations.Browse, BrowseSecretsParams("pass")).ok)
                }
                answers(management = false, fixture = fixture) { ask ->
                    listOf(SecretOperations.Status to Unit, SecretOperations.Refresh to Unit).forEach { (operation, params) ->
                        assertEquals(WireErrorReason.Management, ask(operation, params).error?.reason, operation.name)
                    }
                    assertEquals(WireErrorReason.Management, ask(SecretOperations.Connect, ConnectSecretsParams("pass", "tok")).error?.reason)
                    assertTrue(provider.stored == "good", "a refused connect leaves the token alone")
                }
            }
        }

        test("provider failures reach neither the wire, the log nor a status") {
            with(it) {
                val provider = StoredSecretProvider()
                val secrets = Secrets(listOf(provider))
                val fixture = RuntimeFixture(secrets = secrets)
                val logged = mutableListOf<Throwable>()
                val connect = Frame.Request("c", SecretOperations.Connect.name, ProtocolJson.encodeToJsonElement(ConnectSecretsParams.serializer(), ConnectSecretsParams("pass", SENTINEL)))
                val response = respond(connect, SecretOperations.Connect, logFailure = { e, _ -> logged += e }) { secrets.connect("pass", SENTINEL) }
                assertEquals(WireErrorCode.Internal, response.error?.code)
                assertFalse(SENTINEL in response.toString())
                val failure = assertEquals(1, logged.size).let { logged.single() }
                failure.assertNoSentinel()
                assertTrue(failure.suppressedExceptions.isEmpty() && failure.cause == null)
                val browse = Frame.Request("b", SecretOperations.Browse.name, ProtocolJson.encodeToJsonElement(BrowseSecretsParams.serializer(), BrowseSecretsParams("pass", listOf("boom"))))
                logged.clear()
                assertFalse(SENTINEL in respond(browse, SecretOperations.Browse, logFailure = { e, _ -> logged += e }) { secrets.browse("pass", listOf("boom")) }.toString())
                logged.single().assertNoSentinel()
                answers(management = true, fixture = fixture) { ask ->
                    provider.statusFails = true
                    val status = ask(SecretOperations.Status, Unit)
                    assertTrue(status.ok)
                    assertFalse(SENTINEL in status.toString())
                    assertTrue(SecretRefusal.CheckFailed.text in status.toString())
                    assertFalse(SENTINEL in ask(SecretOperations.Disconnect, SecretProviderRef("pass")).toString())
                    assertTrue(SecretRefusal.CheckFailed.text in ask(SecretOperations.Disconnect, SecretProviderRef("pass")).toString())
                }
            }
        }

        test("a provider's IllegalArgumentException is sanitized on every secrets route") {
            with(it) {
                val provider = StoredSecretProvider().apply { failure = leakyFailure(argument = true) }
                val secrets = Secrets(listOf(provider))
                val logged = mutableListOf<Throwable>()
                val connect = Frame.Request("c", SecretOperations.Connect.name, ProtocolJson.encodeToJsonElement(ConnectSecretsParams.serializer(), ConnectSecretsParams("pass", SENTINEL)))
                val direct = respond(connect, SecretOperations.Connect, logFailure = { e, _ -> logged += e }) { secrets.connect("pass", SENTINEL) }
                assertEquals(WireErrorCode.Internal, direct.error?.code)
                assertFalse(SENTINEL in direct.toString())
                logged.single().assertNoSentinel()
                assertTrue(logged.single().suppressedExceptions.isEmpty())
                provider.statusFails = true
                answers(management = true, fixture = RuntimeFixture(secrets = secrets)) { ask ->
                    val response = ask(SecretOperations.Connect, ConnectSecretsParams("pass", SENTINEL))
                    assertEquals(WireErrorCode.Internal, response.error?.code)
                    assertFalse(SENTINEL in response.toString())
                    assertFalse(SENTINEL in ask(SecretOperations.Status, Unit).toString())
                }
            }
        }

        test("a malformed connect never echoes its payload") {
            with(it) {
                val fixture = RuntimeFixture(secrets = Secrets(listOf(StoredSecretProvider())))
                answers(management = true, fixture = fixture) { ask ->
                    val malformed = buildJsonObject {
                        put("scheme", buildJsonObject { put("nested", SENTINEL) })
                        put("token", SENTINEL)
                    }
                    val response = ask(Method(SecretOperations.Connect.name, JsonObject.serializer(), Unit.serializer()), malformed)
                    assertEquals(WireErrorCode.InvalidParams, response.error?.code)
                    assertEquals("Invalid params for secrets.connect", response.error?.message)
                    assertFalse(SENTINEL in response.toString())
                }
            }
        }

        test("a replayed connect or disconnect undoes a newer one, so neither is resent") {
            with(it) {
                val provider = StoredSecretProvider()
                val fixture = RuntimeFixture(secrets = Secrets(listOf(provider)))
                answers(management = true, fixture = fixture) { ask ->
                    assertTrue(ask(SecretOperations.Connect, ConnectSecretsParams("pass", "first")).ok)
                    assertTrue(ask(SecretOperations.Connect, ConnectSecretsParams("pass", "second")).ok)
                    assertTrue(ask(SecretOperations.Connect, ConnectSecretsParams("pass", "first")).ok)
                    assertTrue(provider.stored == "first", "a late connect replaces the newer token")
                    assertTrue(ask(SecretOperations.Disconnect, SecretProviderRef("pass")).ok)
                    assertTrue(ask(SecretOperations.Connect, ConnectSecretsParams("pass", "third")).ok)
                    assertTrue(ask(SecretOperations.Disconnect, SecretProviderRef("pass")).ok)
                    assertNull(provider.stored, "a late disconnect signs out the newer token")
                    assertTrue(ask(SecretOperations.Refresh, Unit).ok)
                    assertTrue(ask(SecretOperations.Refresh, Unit).ok)
                }
                assertEquals(Retry.Never, SecretOperations.Connect.retry)
                assertEquals(Retry.Never, SecretOperations.Disconnect.retry)
                assertEquals(Retry.Idempotent, SecretOperations.Refresh.retry)
            }
        }

        test("a bound operation sends only its declared errors, by phase") {
            with(it) {
                var ran = 0
                val routes = routes {
                    bind(Probes.Find) { name ->
                        ran++
                        when (name) {
                            "boom" -> error("Secret detail")
                            "undeclared" -> throw ServerException(AgentError.OnlyAgent)
                            "blank" -> require(false) { "Give a name" }
                            "thrown" -> throw ServerException(ProbeError.Missing("thrown"))
                            "corrupt" -> throw SerializationException("Stored data is broken")
                        }
                        raise(ProbeError.Missing(name))
                    }
                }
                answers(management = false, routes) { ask ->
                    assertEquals(WireErrorReason.Management, ask(Probes.Find, "x").error?.reason)
                    assertEquals(0, ran, "the capability check runs before the handler")
                }
                answers(management = true, routes) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No probe 'x'"), ask(Probes.Find, "x").error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No probe 'thrown'"), ask(Probes.Find, "thrown").error)
                    listOf("boom", "undeclared", "blank", "corrupt").forEach { name ->
                        val error = assertNotNull(ask(Probes.Find, name).error)
                        assertEquals(WireErrorCode.Internal, error.code, name)
                        val trace = assertNotNull((error.data as? JsonObject)?.get("traceId")?.jsonPrimitive?.content)
                        assertEquals("The Server failed (trace $trace)", error.message)
                    }
                    assertEquals(WireErrorCode.InvalidParams, ask(Method(Probes.Find.name, Int.serializer(), Unit.serializer()), 1).error?.code)
                    assertEquals(6, ran)
                }
            }
        }
    }
}
