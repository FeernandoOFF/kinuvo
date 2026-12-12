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
import kinuvo.protocol.model.CustomEndpointParams
import kinuvo.protocol.model.ProviderModelRef
import kinuvo.protocol.model.ProviderRef
import kinuvo.protocol.model.ProviderSignInParams
import kinuvo.protocol.model.SetProviderApiKeyParams
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.model.DeviceCode
import kinuvo.protocol.model.ProviderAccount
import kinuvo.protocol.model.ProviderDownloads
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.server.plugin.ModelDownloads
import kinuvo.server.plugin.ProviderAuth
import kinuvo.server.providers.ModelProvider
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
import kinuvo.protocol.board.CreateTaskParams
import kinuvo.protocol.board.TaskOperations
import kinuvo.protocol.board.TaskProviderRef
import kinuvo.protocol.board.TasksParams
import kinuvo.protocol.board.UpdateTaskParams
import kinuvo.protocol.routine.CreateRoutineParams
import kinuvo.protocol.routine.RoutineOperations
import kinuvo.protocol.routine.RoutineParams
import kinuvo.protocol.routine.RoutineSpec
import kinuvo.protocol.routine.UpdateRoutineParams
import kinuvo.server.plugin.ProviderTask
import kinuvo.server.plugin.TaskAccessDenied
import kinuvo.server.plugin.TaskApp
import kinuvo.server.plugin.TaskChange
import kinuvo.server.plugin.TaskList
import kinuvo.protocol.artifact.ArtifactFileRef
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.artifact.ArtifactRef
import kinuvo.protocol.artifact.ArtifactSave
import kinuvo.protocol.artifact.ArtifactStateSet
import kinuvo.server.artifacts.Artifacts
import kotlinx.serialization.json.JsonPrimitive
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
    suspend fun answers(management: Boolean, routes: Routes = serverRoutes(), link: Boolean = false, devices: List<ToolDevice> = emptyList(), fixture: RuntimeFixture = RuntimeFixture(), block: suspend (suspend (RequestType<*, *>, Any?) -> Frame.Response) -> Unit) {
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

        test("declared provider errors reach the client with their code and message") {
            with(it) {
                val failing = object : ProviderAuth {
                    override suspend fun signIn(redirectUri: String, anotherAccount: Boolean, requestConsent: Boolean): String = error("Sign-in is down")
                    override suspend fun account() = ProviderAccount(false)
                    override suspend fun login(show: (DeviceCode) -> Unit) {}
                    override suspend fun logout() {}
                }
                val busy = object : ModelDownloads {
                    override val changes = emptyFlow<ProviderDownloads>()
                    override fun state() = ProviderDownloads()
                    override fun download(model: String) { requireNotNull(model.takeIf { it == "known" }) { "No on-device model '$model'" }; check(false) { "A download is already active" } }
                    override fun cancel() {}
                    override suspend fun remove(model: String) {}
                }
                val provider = object : ModelProvider {
                    override val id = "fake"
                    override suspend fun models() = listOf(ModelInfo("text"))
                    override val auth = failing
                    override val downloads = busy
                }
                val plain = object : ModelProvider { override val id = "plain" }
                answers(management = true, fixture = RuntimeFixture(providers = listOf(provider, plain))) { ask ->
                    assertEquals(WireError(WireErrorCode.InvalidParams, "plain needs no sign-in"), ask(ProviderOperations.Login, ProviderRef("plain")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "plain downloads no models"), ask(ProviderOperations.CancelDownload, ProviderRef("plain")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No model provider 'nope'"), ask(ProviderOperations.SignIn, ProviderSignInParams("nope", "http://localhost/cb")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No model provider 'nope'"), ask(ProviderOperations.Logout, ProviderRef("nope")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "fake doesn't use an API key"), ask(ProviderOperations.ApiKey, SetProviderApiKeyParams("fake", "key")).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Sign-in is down"), ask(ProviderOperations.SignIn, ProviderSignInParams("fake", "http://localhost/cb")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "No on-device model 'other'"), ask(ProviderOperations.Download, ProviderModelRef("fake", "other")).error)
                    assertEquals(WireError(WireErrorCode.Conflict, "A download is already active"), ask(ProviderOperations.Download, ProviderModelRef("fake", "known")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Choose a model that generates images"), ask(ProviderOperations.SaveImageModel, ProviderModelRef("fake", "text")).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Custom providers are unavailable on this Server"), ask(ProviderOperations.SaveEndpoint, CustomEndpointParams(baseUrl = "http://localhost")).error)
                    assertTrue(ask(ProviderOperations.List, Unit).ok)
                }
            }
        }

        test("a disabled Browser is unavailable and a closed tab is not found, other plugin failures are internal") {
            with(it) {
                val owner = BrowserOwner(AgentId("test"))
                val runtime = RuntimeFixture(listOf(browserPlugin(BrowserOfTest())))
                answers(management = true, fixture = runtime) { ask ->
                    val disabled = WireError(WireErrorCode.Unavailable, "Browser is disabled for this Agent")
                    assertEquals(disabled, ask(ScreenOperations.List, owner).error)
                    assertEquals(disabled, ask(ScreenOperations.Open, ScreenOpen(owner)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No Browser tab 'gone'"), ask(ScreenOperations.Watch, ScreenWatch(ScreenRef("browser", "gone", owner))).error)
                    assertEquals(WireErrorCode.Internal, ask(ScreenOperations.Watch, ScreenWatch(ScreenRef("browser", "broken", owner))).error?.code)
                }
            }
        }

        test("declared artifact errors reach the client with their code and message") {
            with(it) {
                val fixture = RuntimeFixture()
                val page = fixture.artifacts.create(AgentId("main"), null, "Page", "html", "<p/>")
                val missing = WireError(WireErrorCode.NotFound, "No artifact 'nope'")
                answers(management = true, fixture = fixture) { ask ->
                    assertEquals(missing, ask(ArtifactOperations.Get, ArtifactRef("nope")).error)
                    assertEquals(missing, ask(ArtifactOperations.Files, ArtifactRef("nope")).error)
                    assertEquals(missing, ask(ArtifactOperations.ReadFile, ArtifactFileRef("nope", "index.html")).error)
                    assertEquals(missing, ask(ArtifactOperations.Save, ArtifactSave("nope", "x")).error)
                    assertEquals(missing, ask(ArtifactOperations.Delete, ArtifactRef("nope")).error)
                    assertEquals(missing, ask(ArtifactOperations.WatchState, ArtifactRef("nope")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No file 'other.js' in '${page.id}'"), ask(ArtifactOperations.ReadFile, ArtifactFileRef(page.id, "other.js")).error)
                    assertEquals(WireError(WireErrorCode.Conflict, "Watch the artifact's state before setting it"), ask(ArtifactOperations.SetState, ArtifactStateSet(page.id, JsonPrimitive(1))).error)
                    assertEquals(WireErrorCode.InvalidParams, ask(ArtifactOperations.Save, ArtifactSave(page.id, "x".repeat(Artifacts.MAX_CHARS + 1))).error?.code)
                    assertTrue(ask(ArtifactOperations.Delete, ArtifactRef(page.id)).ok)
                    assertEquals(WireError(WireErrorCode.NotFound, "No artifact '${page.id}'"), ask(ArtifactOperations.Delete, ArtifactRef(page.id)).error)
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

        test("task operations send each declared code, and keep access by capability") {
            with(it) {
                val app = object : TaskApp {
                    var lists = listOf(TaskList("inbox", "Inbox"))
                    override suspend fun lists() = lists
                    override suspend fun tasks(listId: String, includeDone: Boolean) = emptyList<ProviderTask>()
                    var denied = false
                    override suspend fun authorize() { if (denied) throw TaskAccessDenied("Enable Kinuvo in System Settings.") }
                    override suspend fun task(id: String): ProviderTask? = null
                    override suspend fun create(listId: String, title: String, notes: String, due: kotlinx.datetime.LocalDate?): ProviderTask = error("Not used")
                    override suspend fun update(taskId: String, change: TaskChange): ProviderTask = error("Not used")
                }
                val fixture = RuntimeFixture(taskApp = app)
                answers(management = false, fixture = fixture) { ask ->
                    assertTrue(ask(TaskOperations.Lists, Unit).ok)
                    assertEquals(WireError(WireErrorCode.NotFound, "No task 'gone'"), ask(TaskOperations.Update, UpdateTaskParams("gone", title = "x")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No list 'Work'; lists: Inbox"), ask(TaskOperations.Create, CreateTaskParams("Plan", list = "Work")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(TaskOperations.Create, CreateTaskParams("Plan", assignee = AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "title is required"), ask(TaskOperations.Create, CreateTaskParams(" ")).error)
                    assertEquals(WireErrorReason.Management, ask(TaskOperations.Settings, Unit).error?.reason)
                    assertEquals(WireErrorReason.Management, ask(TaskOperations.ProviderLists, TaskProviderRef("local")).error?.reason)
                }
                app.lists = emptyList()
                answers(management = false, fixture = fixture) { ask ->
                    assertEquals(WireError(WireErrorCode.Unavailable, "No task lists; add one in your task app or in Settings"), ask(TaskOperations.Create, CreateTaskParams("Plan")).error)
                }
                answers(management = true, fixture = fixture) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No task provider 'nope'; available: local"), ask(TaskOperations.ProviderLists, TaskProviderRef("nope")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No task provider 'nope'; available: local"), ask(TaskOperations.Authorize, TaskProviderRef("nope")).error)
                    assertTrue(ask(TaskOperations.Authorize, TaskProviderRef("local")).ok)
                    app.denied = true
                    assertEquals(WireError(WireErrorCode.Forbidden, "Enable Kinuvo in System Settings."), ask(TaskOperations.Authorize, TaskProviderRef("local")).error)
                }
                answers(management = false, link = true, fixture = fixture) { ask ->
                    assertEquals(WireError(WireErrorCode.Forbidden, "Execution link does not allow this operation"), ask(TaskOperations.Lists, Unit).error)
                }
            }
        }

        test("routine operations send each declared code, for management only") {
            with(it) {
                val agent = AgentId("test")
                val spec = RoutineSpec(name = "Brief", prompt = "Summarize", every = "1h")
                answers(management = false) { ask ->
                    assertEquals(WireErrorReason.Management, ask(RoutineOperations.List, AgentRef(agent)).error?.reason)
                    assertEquals(WireErrorReason.Management, ask(RoutineOperations.Create, CreateRoutineParams(agent, spec)).error?.reason)
                }
                answers(management = true) { ask ->
                    assertTrue(ask(RoutineOperations.List, AgentRef(agent)).ok)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(RoutineOperations.List, AgentRef(AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No routine 'gone'"), ask(RoutineOperations.Update, UpdateRoutineParams(agent, "gone", RoutineSpec(enabled = false))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No routine 'gone'"), ask(RoutineOperations.Remove, RoutineParams(agent, "gone")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No session 'nope'"), ask(RoutineOperations.Create, CreateRoutineParams(agent, spec.copy(session = "nope"))).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "No server is running to run it; start one with `kinuvo serve` or the desktop app"), ask(RoutineOperations.Run, RoutineParams(agent, "heartbeat")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Give one of at, every or cron"), ask(RoutineOperations.Create, CreateRoutineParams(agent, RoutineSpec(name = "Brief", prompt = "Summarize"))).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "name is required"), ask(RoutineOperations.Create, CreateRoutineParams(agent, RoutineSpec(prompt = "Summarize", every = "1h"))).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "active hours must look like 08:00-22:00"), ask(RoutineOperations.Create, CreateRoutineParams(agent, spec.copy(activeHours = "late"))).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Bad cron value 'FUNDAY'"), ask(RoutineOperations.Create, CreateRoutineParams(agent, RoutineSpec(name = "Brief", prompt = "Summarize", cron = "0 9 * * FUNDAY"))).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Bad cron value 'FUNDAY'"), ask(RoutineOperations.Update, UpdateRoutineParams(agent, "heartbeat", RoutineSpec(cron = "0 9 * * FUNDAY"))).error)
                    val created = ask(RoutineOperations.Create, CreateRoutineParams(agent, spec))
                    assertTrue(created.ok, created.error?.message)
                }
                val broken = RuntimeFixture().apply { routineStorageFailure = SerializationException("Stored routines are broken") }
                answers(management = true, fixture = broken) { ask ->
                    val error = assertNotNull(ask(RoutineOperations.Create, CreateRoutineParams(agent, spec)).error)
                    assertEquals(WireErrorCode.Internal, error.code)
                    assertTrue("Stored routines" !in error.message)
                }
                answers(management = false, link = true) { ask ->
                    assertEquals(WireError(WireErrorCode.Forbidden, "Execution link does not allow this operation"), ask(RoutineOperations.List, AgentRef(agent)).error)
                }
            }
        }
    }
}
