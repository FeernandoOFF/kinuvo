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
import kinuvo.protocol.browser.BrowserOwner
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.browser.BrowserCommand
import kinuvo.protocol.browser.BrowserFrame
import kinuvo.protocol.browser.BrowserTab
import kinuvo.protocol.plugin.PluginDefinition
import kinuvo.protocol.screen.ScreenCapabilities
import kinuvo.protocol.screen.ScreenDelivery
import kinuvo.protocol.screen.ScreenOpen
import kinuvo.protocol.screen.ScreenSample
import kinuvo.server.plugin.BrowserService
import kinuvo.server.plugin.BrowserTabNotFound
import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.ScreenSource
import kinuvo.server.plugin.ServerPlugin
import kotlinx.coroutines.flow.emptyFlow
import kinuvo.protocol.screen.ScreenControlRequest
import kinuvo.protocol.screen.ScreenFrameAck
import kinuvo.protocol.screen.ScreenInfo
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.screen.ScreenRef
import kinuvo.protocol.screen.ScreenWatch
import kinuvo.protocol.knowledge.KnowledgeChangesParams
import kinuvo.protocol.knowledge.KnowledgeChangeRef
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
    companion object : ErrorType<ProbeError>(ProbeError::class, "probe", WireErrorCode.NotFound)
}

private object Probes : OperationFamily<ProbeError>(ProbeError, since = ProtocolVersion.Current) {
    val Find = query("probe.find", String.serializer(), Unit.serializer(), Capability.Management)
}

private class BrowserOfTest : BrowserService {
    private var check: suspend (BrowserOwner) -> Unit = {}
    private val owner = BrowserOwner(AgentId("test"))
    override fun authorize(check: suspend (BrowserOwner) -> Unit) { this.check = check }
    override suspend fun owners() = listOf(owner)
    override suspend fun tabs(owner: BrowserOwner): List<BrowserTab> { check(owner); return listOf(BrowserTab("live", AgentId("test"), "Page", "about:blank")) }
    override suspend fun gate(owner: BrowserOwner, tabId: String) = when (tabId) {
        "live" -> ScreenGate()
        "broken" -> error("Plugin bug")
        else -> throw BrowserTabNotFound(tabId)
    }
    override fun screen(owner: BrowserOwner, tabId: String) = object : ScreenSource {
        override val ref = ScreenRef("browser", tabId, owner)
        override val capabilities = ScreenCapabilities(ScreenDelivery.Continuous, setOf("tap"))
        override fun frames(thumbnail: Boolean) = emptyFlow<ScreenSample>()
    }
    override fun openingGate(owner: BrowserOwner) = ScreenGate()
    override suspend fun userCommand(command: BrowserCommand): BrowserFrame? { check(command.owner); return null }
    override suspend fun command(command: BrowserCommand, user: Boolean): BrowserFrame? = null
}

private fun browserPlugin(browser: BrowserService) = object : ServerPlugin {
    override val definition = PluginDefinition("test.wireerrorstest.browser", "Test")
    override val browser = browser
}

private class WireErrorsTestFixture {
    suspend fun answers(management: Boolean, routes: Routes = serverRoutes(), link: Boolean = false, devices: List<ToolDevice> = emptyList(), runtimeFixture: RuntimeFixture = RuntimeFixture(), block: suspend (suspend (RequestType<*, *>, Any?) -> Frame.Response) -> Unit) {
        val requests = Channel<Frame>(Channel.UNLIMITED)
        val responses = Channel<Frame.Response>(Channel.UNLIMITED)
        val auth = object : PeerRegistry {
            override fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun management(token: String) = management
            override fun toolDevices() = devices
            override fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
        }
        val links = RemoteLinks()
        val token = if (link) links.grant(ExposureGrant("peer", setOf(AgentId("test")))) else "token"
        val runtime = ServerRuntime(runtimeFixture.runtime(), auth, routes, remoteLinks = links)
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

        test("declared screen errors reach the client with their code and message") {
            with(it) {
                val device = ToolDevice("source", "Computer", setOf(DeviceToolKind.Computer))
                val computer = ScreenRef("computer", "source")
                val browser = ScreenRef("browser", "tab", BrowserOwner(AgentId("test")))
                answers(management = true, devices = listOf(device)) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No Computer 'nope'"), ask(ScreenOperations.Control, ScreenControlRequest(ScreenRef("computer", "nope"), 0, true)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No Computer 'nope'"), ask(ScreenOperations.Watch, ScreenWatch(ScreenRef("computer", "nope"))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "Unknown Screen subscription"), ask(ScreenOperations.Ack, ScreenFrameAck("gone", "e", 1)).error)
                    assertEquals(WireError(WireErrorCode.Conflict, "Screen control changed"), ask(ScreenOperations.Control, ScreenControlRequest(computer, 9, true)).error)
                    assertEquals(WireError(WireErrorCode.Conflict, "Screen control changed"), ask(ScreenOperations.Control, ScreenControlRequest(computer, 9, false)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(ScreenOperations.List, BrowserOwner(AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser is unavailable on this Server"), ask(ScreenOperations.List, BrowserOwner(AgentId("test"))).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser is unavailable on this Server"), ask(ScreenOperations.Control, ScreenControlRequest(browser, 0, true)).error)
                    assertEquals(WireErrorCode.InvalidParams, ask(ScreenOperations.Control, ScreenControlRequest(ScreenRef("other", "x"), 0, true)).error?.code)
                    assertTrue(ask(Api.SaveHarnessConnection, HarnessConnection("harness", "Harness", ExecutionConnection.Acp(listOf("agent")))).ok)
                    val registered = ask(Api.RegisterExternalAgent, AgentRegistration(AgentId("managed"), "Managed", "harness", cwd = "/work", remoteAgentId = "test"))
                    assertTrue(registered.ok, registered.error.toString())
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser is managed by this Agent's harness and isn't available in Kinuvo"), ask(ScreenOperations.List, BrowserOwner(AgentId("managed"))).error)
                }
            }
        }

        test("a disabled Browser is unavailable and a closed tab is not found, other plugin failures are internal") {
            with(it) {
                val owner = BrowserOwner(AgentId("test"))
                val runtime = RuntimeFixture(listOf(browserPlugin(BrowserOfTest())))
                answers(management = true, runtimeFixture = runtime) { ask ->
                    val disabled = WireError(WireErrorCode.Unavailable, "Browser is disabled for this Agent")
                    assertEquals(disabled, ask(ScreenOperations.List, owner).error)
                    assertEquals(disabled, ask(ScreenOperations.Open, ScreenOpen(owner)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No Browser tab 'gone'"), ask(ScreenOperations.Watch, ScreenWatch(ScreenRef("browser", "gone", owner))).error)
                    assertEquals(WireErrorCode.Internal, ask(ScreenOperations.Watch, ScreenWatch(ScreenRef("browser", "broken", owner))).error?.code)
                }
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
