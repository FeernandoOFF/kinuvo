package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.knowledge.KnowledgeChangesParams
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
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
    companion object : ErrorType<ProbeError>("probe", WireErrorCode.NotFound)
}

private object Probes : OperationFamily<ProbeError>(ProbeError, since = ProtocolVersion.Current) {
    val Find = query("probe.find", String.serializer(), Unit.serializer(), Capability.Management)
}

private class WireErrorsTestFixture {
    suspend fun answers(management: Boolean, routes: Routes = serverRoutes(), block: suspend (suspend (RequestType<*, *>, Any?) -> Frame.Response) -> Unit) {
        val requests = Channel<Frame>(Channel.UNLIMITED)
        val responses = Channel<Frame.Response>(Channel.UNLIMITED)
        val auth = object : PeerRegistry {
            override fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun management(token: String) = management
            override fun toolDevices() = emptyList<ToolDevice>()
            override fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
        }
        val runtime = ServerRuntime(RuntimeFixture().runtime(), auth, routes)
        val connection = object : FrameConnection {
            override val incoming = requests.receiveAsFlow()
            override suspend fun send(frame: Frame) { if (frame is Frame.Response) responses.send(frame) }
            override suspend fun close() { requests.close() }
        }
        coroutineScope {
            val serving = launch { runtime.serve(connection) }
            try {
                withTimeout(10_000) {
                    requests.send(Frame.Request("connect", Api.Connect.name, ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("device", token = "token"))))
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

        test("catalog operations need their declared capabilities") {
            with(it) {
                answers(management = false) { ask ->
                    assertTrue(ask(KnowledgeOperations.Changes, KnowledgeChangesParams()).ok)
                    val refused = ask(KnowledgeOperations.Settings, Unit).error
                    assertEquals(WireErrorCode.Forbidden, refused?.code)
                    assertEquals(WireErrorReason.Management, refused?.reason)
                }
                answers(management = true) { ask -> assertTrue(ask(KnowledgeOperations.Settings, Unit).ok) }
            }
        }

        test("a bound operation raises only its declared errors, sent by code") {
            with(it) {
                var ran = 0
                val routes = routes {
                    bind(Probes.Find) { name -> ran++; if (name == "boom") error("Boom"); raise(ProbeError.Missing(name)) }
                }
                answers(management = false, routes) { ask ->
                    assertEquals(WireErrorReason.Management, ask(Probes.Find, "x").error?.reason)
                    assertEquals(0, ran, "the capability check runs before the handler")
                }
                answers(management = true, routes) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No probe 'x'"), ask(Probes.Find, "x").error)
                    assertEquals(WireError(WireErrorCode.Internal, "Boom"), ask(Probes.Find, "boom").error)
                    assertEquals(WireErrorCode.InvalidParams, ask(Method(Probes.Find.name, Int.serializer(), Unit.serializer()), 1).error?.code)
                    assertEquals(2, ran)
                }
            }
        }
    }
}
