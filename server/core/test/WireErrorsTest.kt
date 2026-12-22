package kinuvo.server

import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.agent.AgentError
import kinuvo.protocol.agent.AgentOperations
import arrow.core.raise.either
import kinuvo.protocol.provider.ProviderError
import kotlinx.serialization.SerializationException
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.*
import kinuvo.protocol.runtime.BootstrapRuntime
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.agent.CreateAgentParams
import kinuvo.protocol.agent.TestExecParams
import kinuvo.protocol.agent.UpdateAgentParams
import kinuvo.protocol.approval.TrustRules
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.push.PushParams
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.service.SaveServiceParams
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.ServiceOperations
import kinuvo.protocol.service.ServiceRef
import kinuvo.protocol.service.ServiceSettings
import kinuvo.protocol.service.TestServiceParams
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.execution.JoinRemoteLink
import kinuvo.protocol.execution.SaveRemoteLink
import kinuvo.server.execution.RemoteLinks
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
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
import kinuvo.protocol.browser.BrowserOwner
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.browser.BrowserAction
import kinuvo.protocol.browser.BrowserCommand
import kinuvo.protocol.browser.BrowserOperations
import kinuvo.protocol.browser.BrowserPresentationRequest
import kinuvo.protocol.computer.ComputerAction
import kinuvo.protocol.computer.ComputerActionKind
import kinuvo.protocol.computer.ComputerInputParams
import kinuvo.protocol.computer.ComputerOperations
import kinuvo.protocol.computer.TakeoverParams
import kinuvo.protocol.computer.WatchComputerParams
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
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.screen.ScreenRef
import kinuvo.protocol.screen.ScreenWatch
import kinuvo.harness.Agent
import kinuvo.protocol.agent.ConfigScope
import kinuvo.protocol.mcp.McpAppRequest
import kinuvo.protocol.mcp.McpAppToolRequest
import kinuvo.protocol.mcp.McpLogin
import kinuvo.protocol.mcp.McpLoginCompleteParams
import kinuvo.protocol.mcp.McpLoginParams
import kinuvo.protocol.mcp.McpOperations
import kinuvo.protocol.mcp.McpParams
import kinuvo.protocol.mcp.McpServerInfo
import kinuvo.protocol.mcp.McpTestResult
import kinuvo.protocol.mcp.SaveMcpParams
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.capability.CapabilitiesParams
import kinuvo.protocol.reflection.ReviewReflectionParams
import kinuvo.protocol.session.CancelQueuedParams
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.ConfigureSessionParams
import kinuvo.protocol.session.HistoryParams
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionError
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.session.SessionsParams
import kinuvo.protocol.session.SetHarnessOptionParams
import kinuvo.protocol.session.StopParams
import kinuvo.protocol.session.SubscribeParams
import kinuvo.protocol.session.UnsubscribeParams
import kinuvo.protocol.session.UpdateSessionParams
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.skill.SaveSkillParams
import kinuvo.protocol.skill.SkillOperations
import kinuvo.protocol.skill.SkillParams
import kinuvo.server.plugin.McpAgentNotFound
import kinuvo.server.plugin.McpInvalid
import kinuvo.server.plugin.McpManagement
import kinuvo.server.plugin.McpServerNotFound
import kinuvo.server.plugin.McpSignInFailed
import kinuvo.server.plugin.McpSignInRequired
import kinuvo.protocol.board.CreateTaskParams
import kinuvo.protocol.board.TaskOperations
import kinuvo.protocol.board.TaskProviderRef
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
import kinuvo.protocol.session.AttachmentOperations
import kinuvo.protocol.session.AttachmentRef
import kinuvo.protocol.session.UploadAttachmentParams
import kinuvo.protocol.surface.SurfaceImageParams
import kinuvo.protocol.surface.SurfaceOperations
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.SynthesizeParams
import kinuvo.protocol.voice.TranscribeParams
import kinuvo.protocol.voice.VoiceModel
import kinuvo.protocol.voice.VoiceModelKind
import kinuvo.protocol.voice.VoiceModelsState
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.protocol.voice.VoiceSelection
import kinuvo.server.plugin.ServerVoice
import kinuvo.server.plugin.VoiceProviders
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
import kinuvo.protocol.operation.Retry
import arrow.core.raise.context.raise
import kinuvo.server.rpc.routes
import kinuvo.server.devices.*
import kinuvo.server.rpc.serverRoutes
import kotlinx.coroutines.*
import kotlinx.serialization.builtins.serializer
import kotlin.test.*

private sealed class ProbeError(override val code: String, override val message: String) : OperationError {
    data class Missing(val name: String) : ProbeError(WireErrorCode.NotFound, "No probe '$name'")
    companion object : ErrorType<ProbeError>(ProbeError::class, "probe", WireErrorCode.NotFound)
}

private object Probes : OperationFamily<ProbeError>(ProbeError, since = CatalogVersion.Current) {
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

private class McpOfTest : McpManagement {
    override suspend fun mcpServers(agent: Agent) = emptyList<McpServerInfo>()
    override suspend fun saveMcp(p: SaveMcpParams, createOnly: Boolean): McpServerInfo = when (p.server.name) {
        "bad" -> throw McpInvalid("Give either a command (stdio) or a url (http)")
        "boom" -> error("Failed with token abc123")
        else -> p.server
    }
    override suspend fun removeMcp(p: McpParams) { throw McpServerNotFound(p.name, ConfigScope.Shared) }
    override suspend fun testMcp(p: McpParams): McpTestResult { throw if (p.name == "locked") McpSignInRequired("MCP server 'locked' needs sign-in") else McpServerNotFound(p.name) }
    override suspend fun loginMcp(p: McpLoginParams): McpLogin { throw McpSignInFailed("Couldn't find the OAuth settings of https://auth.example") }
    override suspend fun completeMcpLogin(p: McpLoginCompleteParams): McpServerInfo { throw McpAgentNotFound(AgentId("gone")) }
    override suspend fun logoutMcp(p: McpParams) {}
    override suspend fun removeAgent(id: AgentId) {}
}

private fun mcpPlugin(mcp: McpManagement) = object : ServerPlugin {
    override val definition = PluginDefinition("test.wireerrorstest.mcp", "Test")
    override val mcp = mcp
}

private fun browserPlugin(browser: BrowserService) = object : ServerPlugin {
    override val definition = PluginDefinition("test.wireerrorstest.browser", "Test")
    override val browser = browser
}

private class VoiceOfTest : ServerVoice {
    override val providers = VoiceProviders()
    override fun state() = VoiceModelsState(models = listOf(VoiceModel("whisper-tiny", "Whisper", VoiceModelKind.Transcription, "MIT", "test", "en", emptyList())))
    override fun download(id: String) = check(false) { "A download is already active" }
    override fun cancelDownload() {}
    override suspend fun remove(id: String) {}
    override suspend fun select(selection: VoiceSelection) = require(false) { "Download this model first" }
    override fun language(language: String) = require(false) { "Unsupported language" }
}

private fun voicePlugin(voice: ServerVoice) = object : ServerPlugin {
    override val definition = PluginDefinition("test.wireerrorstest.voice", "Test")
    override val voice = voice
}

private class WireErrorsTestFixture {
    suspend fun answers(management: Boolean, routes: Routes = serverRoutes(), link: Boolean = false, devices: List<ToolDevice> = emptyList(), fixture: RuntimeFixture = RuntimeFixture(), block: suspend (suspend (RequestType<*, *>, Any?) -> TestReply) -> Unit) {
        val auth = object : PeerRegistry {
            override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun management(token: String) = management
            override fun deviceOf(token: String) = "device"
            override fun toolDevices() = devices
            override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
        }
        val links = testRemoteLinks()
        val token = if (link) links.grant(ExposureGrant("peer", setOf(AgentId("test")))) else "token"
        val runtime = ServerRuntime(fixture.runtime(), auth, routes, remoteLinks = links, executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
        try {
            withTimeout(10_000) {
                assertIs<Outcome.Ok<BootstrapResult>>((runtime.operations as BootstrapRuntime).bootstrap(BootstrapParams("device"), Credential(token)))
                val attachment = runtime.operations.attach(Credential(token), "test")
                try {
                    val events = assertIs<Outcome.Ok<Flow<ServerEvent>>>(runtime.operations.events(emptySet(), Credential(token), "test"))
                    coroutineScope {
                        val listening = launch(start = CoroutineStart.UNDISPATCHED) { events.value.collect {} }
                        try {
                            block { method, params ->
                                @Suppress("UNCHECKED_CAST") val m = method as RequestType<Any?, *>
                                runtime.operations.reply(m, params, Credential(token), "test")
                            }
                        } finally { listening.cancelAndJoin() }
                    }
                } finally { attachment.detach() }
            }
        } finally { runtime.close() }
    }
}

val WireErrorsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { WireErrorsTestFixture() } asContextForEach {
        test("management refusals say why") {
            with(it) {
                answers(management = false) { ask ->
                    val refused = ask(AgentOperations.ServerRules, Unit).error
                    assertEquals(WireErrorCode.Forbidden, refused?.code)
                    assertEquals(WireErrorReason.Management, refused?.reason)
                }
            }
        }

        test("raised feature errors keep their code and message") {
            with(it) {
                answers(management = true) { ask ->
                    val missing = ask(AgentOperations.Get, AgentRef(AgentId("nobody"))).error
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), missing)
                    assertNull(missing?.reason)
                    assertEquals(WireError(WireErrorCode.NotFound, "Unknown method nope"), ask(RawRequest("nope", Unit.serializer(), Unit.serializer()), Unit).error)
                }
            }
        }

        test("each credential's access, frame by frame") {
            with(it) {
                val management = WireError(WireErrorCode.Forbidden, MANAGEMENT_REQUIRED, buildJsonObject { put("reason", WireErrorReason.Management) })
                val restricted = WireError(WireErrorCode.Forbidden, "Execution link does not allow this operation")
                val nope = RawRequest("nope", Unit.serializer(), Unit.serializer())
                fun unknown(method: RequestType<*, *>) = WireError(WireErrorCode.NotFound, "Unknown method ${method.name}")
                val presence = PresenceParams(active = true)
                val remote = Unit
                answers(management = false) { ask ->
                    assertTrue(ask(DeviceOperations.Presence, presence).ok)
                    assertTrue(ask(KnowledgeOperations.Changes, KnowledgeChangesParams()).ok)
                    assertEquals(management, ask(KnowledgeOperations.Settings, Unit).error)
                    assertEquals(unknown(ExecutionOperations.RemoteAgents), ask(ExecutionOperations.RemoteAgents, remote).error)
                    assertEquals(management, ask(nope, Unit).error)
                }
                answers(management = true) { ask ->
                    assertTrue(ask(DeviceOperations.Presence, presence).ok)
                    assertTrue(ask(KnowledgeOperations.Settings, Unit).ok)
                    assertEquals(WireError(WireErrorCode.NotFound, "No change 'missing'"), ask(KnowledgeOperations.Undo, KnowledgeChangeRef("missing")).error)
                    assertEquals(unknown(ExecutionOperations.RemoteAgents), ask(ExecutionOperations.RemoteAgents, remote).error)
                    assertEquals(unknown(nope), ask(nope, Unit).error)
                }
                answers(management = false, link = true) { ask ->
                    assertTrue(ask(DeviceOperations.Presence, presence).ok)
                    assertTrue(ask(ExecutionOperations.RemoteAgents, remote).ok)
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
                    assertTrue(ask(ExecutionOperations.SaveConnection, HarnessConnection("harness", "Harness", ExecutionConnection.Acp(listOf("agent")))).ok)
                    val registered = ask(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("managed"), "Managed", "harness", cwd = "/work", remoteAgentId = "test"))
                    assertTrue(registered.ok, registered.error.toString())
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser is managed by this Agent's harness and isn't available in Kinuvo"), ask(ScreenOperations.List, BrowserOwner(AgentId("managed"))).error)
                }
            }
        }

        test("declared execution errors reach the client with their code and message") {
            with(it) {
                answers(management = true) { ask ->
                    val unknown = WireError(WireErrorCode.NotFound, "Unknown Session")
                    assertEquals(unknown, ask(ExecutionOperations.Snapshot, ExecutionRef("nope")).error)
                    assertEquals(unknown, ask(ExecutionOperations.Resume, ExecutionRef("nope")).error)
                    assertEquals(unknown, ask(ExecutionOperations.Close, ExecutionRef("nope")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "Link code not found"), ask(ExecutionOperations.Invite, ExecutionRef("nope")).error)
                    assertEquals(WireErrorCode.InvalidParams, ask(ExecutionOperations.Grant, ExposureGrant("code", emptySet())).error?.code)
                    assertEquals(WireErrorCode.InvalidParams, ask(ExecutionOperations.SaveConnection, HarnessConnection("harness", "Harness", ExecutionConnection.Acp(emptyList()))).error?.code)
                    assertEquals(WireError(WireErrorCode.Unavailable, "The built-in harness is not configurable"), ask(ExecutionOperations.SaveConnection, HarnessConnection("harness", "Harness", ExecutionConnection.BuiltIn)).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Claude Code isn't available on this Server"), ask(ExecutionOperations.SaveConnection, HarnessConnection("claude", "Claude Code", ExecutionConnection.ClaudeCode())).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Unknown execution connection"), ask(ExecutionOperations.SaveAgent, AgentRegistration(AgentId("managed"), "Managed", "nope", cwd = "/work")).error)
                    assertEquals(WireErrorCode.InvalidParams, ask(ExecutionOperations.SaveRemote, SaveRemoteLink("source", "http://127.0.0.1", " ")).error?.code)
                    val noRemote = WireError(WireErrorCode.Unavailable, "Remote Servers unavailable")
                    assertEquals(noRemote, ask(ExecutionOperations.DiscoverRemote, ExecutionRef("source")).error)
                    assertEquals(noRemote, ask(ExecutionOperations.JoinRemote, JoinRemoteLink("source", "invite")).error)
                    assertTrue(ask(ExecutionOperations.Catalog, Unit).ok)
                    assertTrue(ask(ExecutionOperations.Grants, Unit).ok)
                }
                answers(management = false) { ask ->
                    assertEquals(WireErrorReason.Management, ask(ExecutionOperations.Catalog, Unit).error?.reason)
                    assertEquals(WireErrorReason.Management, ask(ExecutionOperations.Grant, ExposureGrant("code", emptySet())).error?.reason)
                    assertEquals(WireError(WireErrorCode.NotFound, "Unknown Session"), ask(ExecutionOperations.Snapshot, ExecutionRef("nope")).error)
                }
            }
        }

        test("declared device and service errors reach the client with their code and message, keeping each credential's access") {
            with(it) {
                val management = WireError(WireErrorCode.Forbidden, MANAGEMENT_REQUIRED, buildJsonObject { put("reason", WireErrorReason.Management) })
                val push = PushParams(PushSubscription("http://relay.test/x", "key", "auth", urgent = true, activity = true))
                val pairing = WireError(WireErrorCode.Unavailable, "This Server can't pair Devices; pair with one started by `kinuvo serve` or the desktop app")
                answers(management = true) { ask ->
                    assertEquals(pairing, ask(DeviceOperations.Pairing, PairingParams()).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No paired Device 'nobody'"), ask(DeviceOperations.Revoke, DeviceRef("nobody")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Push endpoints must use HTTPS"), ask(DeviceOperations.Push, push).error)
                    assertTrue(ask(DeviceOperations.Paired, Unit).ok)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Pick a provider before configuring settings"),
                        ask(ServiceOperations.Save, SaveServiceParams(ServiceKind.Search, ServiceSettings(options = mapOf("k" to "v")))).error)
                    assertTrue(ask(ServiceOperations.Save, SaveServiceParams(ServiceKind.Search, ServiceSettings())).ok)
                    assertTrue(ask(ServiceOperations.Settings, ServiceRef(ServiceKind.Search)).ok)
                    assertTrue(ask(ServiceOperations.Test, TestServiceParams(ServiceKind.Search)).ok)
                }
                answers(management = false) { ask ->
                    assertEquals(management, ask(DeviceOperations.Pairing, PairingParams()).error)
                    assertEquals(management, ask(ServiceOperations.Settings, ServiceRef(ServiceKind.Search)).error)
                    assertEquals(management, ask(ServiceOperations.Test, TestServiceParams(ServiceKind.Search)).error)
                    assertEquals(management, ask(DeviceOperations.Revoke, DeviceRef("someone")).error)
                    assertTrue(ask(DeviceOperations.Paired, Unit).ok)
                }
                answers(management = false, link = true) { ask ->
                    assertTrue(ask(DeviceOperations.Presence, PresenceParams(active = true)).ok)
                    assertEquals(WireError(WireErrorCode.Forbidden, "Execution link does not allow this operation"), ask(DeviceOperations.Paired, Unit).error)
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
                    assertEquals(ProviderError.Failed("Connection refused"), either<ProviderError, Unit> { attempt { throw Exception("Connection refused") } }.leftOrNull())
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

        test("Browser operations declare an unknown Agent, a missing or disabled Browser, refused commands and unavailable settings") {
            with(it) {
                val owner = BrowserOwner(AgentId("test"))
                answers(management = true) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(BrowserOperations.Tabs, BrowserOwner(AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser is unavailable on this Server"), ask(BrowserOperations.Tabs, owner).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser is unavailable on this Server"), ask(BrowserOperations.Presentation, owner).error)
                }
                answers(management = true, fixture = RuntimeFixture(listOf(browserPlugin(BrowserOfTest())))) { ask ->
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser is disabled for this Agent"), ask(BrowserOperations.Tabs, owner).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Browser window settings unavailable"), ask(BrowserOperations.SavePresentation, BrowserPresentationRequest(owner, headless = true, hidden = false)).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Use screens.control and frame-bound screens.input/command"), ask(BrowserOperations.Command, BrowserCommand(owner, BrowserAction.Click, "live")).error)
                }
                answers(management = false) { ask ->
                    listOf(BrowserOperations.Tabs, BrowserOperations.Presentation).forEach { operation ->
                        assertEquals(WireErrorReason.Management, ask(operation, owner).error?.reason, operation.name)
                    }
                }
            }
        }

        test("Computers list for management and refuse the Live view and input operations the Screens replaced") {
            with(it) {
                answers(management = true) { ask ->
                    assertTrue(ask(ComputerOperations.List, Unit).ok)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Use bounded screens.watch"), ask(ComputerOperations.Watch, WatchComputerParams("mac", true)).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Use frame-bound screens.input"), ask(ComputerOperations.Input, ComputerInputParams("mac", ComputerAction(ComputerActionKind.Tap, x = 1, y = 1))).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Use generation-bound screens.control"), ask(ComputerOperations.Takeover, TakeoverParams("mac", true)).error)
                }
                answers(management = false) { ask ->
                    assertEquals(WireErrorReason.Management, ask(ComputerOperations.List, Unit).error?.reason)
                    assertEquals(WireErrorReason.Management, ask(ComputerOperations.Takeover, TakeoverParams("mac", true)).error?.reason)
                }
            }
        }

        test("declared skill errors reach the client with their code and message") {
            with(it) {
                answers(management = true) { ask ->
                    val agent = AgentId("test")
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(SkillOperations.List, AgentRef(AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(SkillOperations.Save, SaveSkillParams(AgentId("nobody"), "notes", "x")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No skill 'notes'"), ask(SkillOperations.Get, SkillParams(agent, "notes")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No skill 'notes'"), ask(SkillOperations.Delete, SkillParams(agent, "notes")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No skill 'notes' in shared skills"), ask(SkillOperations.Delete, SkillParams(agent, "notes", ConfigScope.Shared)).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Skills in extra skill folders are read-only"), ask(SkillOperations.Delete, SkillParams(agent, "notes", ConfigScope.External)).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Invalid skill name 'bad'"), ask(SkillOperations.Save, SaveSkillParams(agent, "bad", "x")).error)
                    assertEquals(WireErrorCode.Internal, ask(SkillOperations.Save, SaveSkillParams(agent, "notes", "x")).error?.code)
                }
            }
        }

        test("declared MCP errors reach the client, other plugin failures are internal with no message") {
            with(it) {
                val agent = AgentId("test")
                answers(management = true, fixture = RuntimeFixture(listOf(mcpPlugin(McpOfTest())))) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(McpOperations.List, AgentRef(AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No MCP server 'docs' in shared config"), ask(McpOperations.Remove, McpParams(agent, "docs", ConfigScope.Shared)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No MCP server 'docs'"), ask(McpOperations.Test, McpParams(agent, "docs")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Give either a command (stdio) or a url (http)"), ask(McpOperations.Save, SaveMcpParams(agent, McpServerInfo("bad"))).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Couldn't find the OAuth settings of https://auth.example"), ask(McpOperations.Login, McpLoginParams(agent, "docs")).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "MCP server 'locked' needs sign-in"), ask(McpOperations.Test, McpParams(agent, "locked")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'gone'"), ask(McpOperations.LoginComplete, McpLoginCompleteParams("http://127.0.0.1:33418/callback?state=s&code=secret")).error)
                    val internal = ask(McpOperations.Save, SaveMcpParams(agent, McpServerInfo("boom"))).error
                    assertEquals(WireErrorCode.Internal, internal?.code)
                    assertTrue("abc123" !in internal?.message.orEmpty())
                    assertTrue(ask(McpOperations.Save, SaveMcpParams(agent, McpServerInfo("docs"))).ok)
                }
            }
        }

        test("a Server without MCP says it isn't installed, and an app call without a stored result is not found") {
            with(it) {
                val agent = AgentId("test")
                val call = McpAppRequest(agent, SessionId("s"), ToolCallId("c"))
                answers(management = true) { ask ->
                    assertEquals(WireError(WireErrorCode.Unavailable, "MCP is not installed on this Server"), ask(McpOperations.Test, McpParams(agent, "docs")).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "MCP is not installed on this Server"), ask(McpOperations.Save, SaveMcpParams(agent, McpServerInfo("docs"))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No MCP App for this call"), ask(McpOperations.AppResource, call).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No MCP App for this call"), ask(McpOperations.AppCallTool, McpAppToolRequest(call, "tool")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(McpOperations.AppCallTool, McpAppToolRequest(call.copy(agentId = AgentId("nobody")), "tool")).error)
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

        test("provider failures reach neither the wire, the log nor a status") {
            with(it) {
                val provider = StoredSecretProvider()
                val secrets = Secrets(listOf(provider))
                val fixture = RuntimeFixture(secrets = secrets)
                val logged = mutableListOf<Throwable>()
                val connect = ProtocolJson.encodeToJsonElement(ConnectSecretsParams.serializer(), ConnectSecretsParams("pass", SENTINEL))
                val response = assertIs<Outcome.Failed>(respond(connect, SecretOperations.Connect, logFailure = { e, _ -> logged += e }) { secrets.connect("pass", SENTINEL) })
                assertEquals(WireErrorCode.Internal, response.error?.code)
                assertFalse(SENTINEL in response.toString())
                val failure = assertEquals(1, logged.size).let { logged.single() }
                failure.assertNoSentinel()
                assertTrue(failure.suppressedExceptions.isEmpty() && failure.cause == null)
                val browse = ProtocolJson.encodeToJsonElement(BrowseSecretsParams.serializer(), BrowseSecretsParams("pass", listOf("boom")))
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
                val connect = ProtocolJson.encodeToJsonElement(ConnectSecretsParams.serializer(), ConnectSecretsParams("pass", SENTINEL))
                val direct = assertIs<Outcome.Failed>(respond(connect, SecretOperations.Connect, logFailure = { e, _ -> logged += e }) { secrets.connect("pass", SENTINEL) })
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
                    val response = ask(RawRequest(SecretOperations.Connect.name, JsonObject.serializer(), Unit.serializer()), malformed)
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

        test("agent operations send each declared code, and gate by capability") {
            with(it) {
                val agent = AgentId("test")
                answers(management = false) { ask ->
                    assertTrue(ask(AgentOperations.List, Unit).ok)
                    assertTrue(ask(AgentOperations.Get, AgentRef(agent)).ok)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(AgentOperations.Get, AgentRef(AgentId("nobody"))).error)
                    listOf(
                        ask(AgentOperations.Create, CreateAgentParams(AgentId("work"))),
                        ask(AgentOperations.Update, UpdateAgentParams(agent, name = "x")),
                        ask(AgentOperations.Delete, AgentRef(agent)),
                        ask(AgentOperations.TestExec, TestExecParams(agent, "none", emptyList())),
                        ask(AgentOperations.ServerRules, Unit),
                        ask(AgentOperations.SaveServerRules, TrustRules()),
                    ).forEach { response -> assertEquals(WireErrorReason.Management, response.error?.reason) }
                }
                answers(management = true) { ask ->
                    assertEquals(WireError(WireErrorCode.Conflict, "Agent 'test' already exists"), ask(AgentOperations.Create, CreateAgentParams(agent)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(AgentOperations.Create, CreateAgentParams(AgentId("work"), cloneFrom = AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(AgentOperations.Update, UpdateAgentParams(AgentId("nobody"), name = "x")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(AgentOperations.Delete, AgentRef(AgentId("nobody"))).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(AgentOperations.TestExec, TestExecParams(AgentId("nobody"), "none", emptyList())).error)
                    assertEquals(WireError(WireErrorCode.Conflict, "Can't delete the only Agent"), ask(AgentOperations.Delete, AgentRef(agent)).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "No model provider 'nope'"), ask(AgentOperations.Update, UpdateAgentParams(agent, provider = "nope", model = "m")).error)
                    assertEquals(WireErrorCode.InvalidParams, ask(AgentOperations.Update, UpdateAgentParams(agent, approvals = "reckless")).error?.code)
                    assertTrue(ask(AgentOperations.Update, UpdateAgentParams(agent, approvals = "reckless")).error?.message.orEmpty().startsWith("approvals must be one of"))
                    assertEquals(WireError(WireErrorCode.InvalidParams, "tools must be among ${ToolNames.OPTIONAL.joinToString()}"), ask(AgentOperations.Update, UpdateAgentParams(agent, tools = listOf("teleport"))).error)
                    assertTrue(ask(AgentOperations.ServerRules, Unit).ok)
                    assertTrue(ask(AgentOperations.SaveServerRules, TrustRules()).ok)
                }
                answers(management = true, link = true) { ask ->
                    assertEquals(WireError(WireErrorCode.Forbidden, "Execution link does not allow this operation"), ask(AgentOperations.List, Unit).error)
                }
            }
        }

        test("session and chat operations send each declared code, and gate by capability") {
            with(it) {
                val agent = AgentId("test")
                val nobody = AgentId("nobody")
                val session = SessionId("ghost")
                answers(management = false) { ask ->
                    assertTrue(ask(SessionOperations.List, SessionsParams(agent)).ok)
                    assertTrue(ask(SessionOperations.History, HistoryParams(agent, session, 0)).ok)
                    assertTrue(ask(SessionOperations.Unsubscribe, UnsubscribeParams(session)).ok)
                    assertTrue(ask(ChatOperations.Stop, StopParams(session)).ok)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(SessionOperations.Capabilities, CapabilitiesParams(nobody)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(SessionOperations.Create, AgentRef(nobody)).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No session 'ghost'"), ask(SessionOperations.Update, UpdateSessionParams(agent, session, title = "x")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(ChatOperations.Send, SendParams(nobody, text = "hi")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Add a message or attachment"), ask(ChatOperations.Send, SendParams(agent, text = " ")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No session 'ghost' for agent 'test'"), ask(ChatOperations.Send, SendParams(agent, session, "hi")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Session does not belong to this Agent"), ask(ChatOperations.CancelQueued, CancelQueuedParams(agent, session, "m")).error)
                    val approval = RespondParams(session, InteractionId("a"), InteractionAnswer.Approval(ApprovalDecision.AllowOnce))
                    assertEquals(WireErrorReason.Management, ask(SessionOperations.Respond, approval).error?.reason)
                    assertEquals(WireError(WireErrorCode.Forbidden, "This action requires management access", buildJsonObject { put("reason", WireErrorReason.Management) }), ask(SessionOperations.Respond, approval).error)
                    listOf(
                        ask(SessionOperations.Configure, ConfigureSessionParams(agent, session, SessionSettings())),
                        ask(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session, "c", "o", "v")),
                        ask(SessionOperations.ReviewReflection, ReviewReflectionParams(agent, session, "p", true)),
                    ).forEach { response -> assertEquals(WireErrorReason.Management, response.error?.reason) }
                }
                answers(management = true) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(SessionOperations.Configure, ConfigureSessionParams(nobody, session, SessionSettings())).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No session 'ghost'"), ask(SessionOperations.Configure, ConfigureSessionParams(agent, session, SessionSettings())).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No session 'ghost'"), ask(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session, "c", "o", "v")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No agent 'nobody'"), ask(SessionOperations.ReviewReflection, ReviewReflectionParams(nobody, session, "p", true)).error)
                    assertEquals(WireErrorCode.Conflict, ask(SessionOperations.ReviewReflection, ReviewReflectionParams(agent, session, "p", true)).error?.code)
                    assertTrue(ask(SessionOperations.Respond, RespondParams(session, InteractionId("a"), InteractionAnswer.Approval(ApprovalDecision.AllowOnce))).ok)
                    val created = ask(SessionOperations.Create, AgentRef(agent))
                    assertTrue(created.ok)
                    assertTrue(ask(SessionOperations.Subscribe, SubscribeParams(agent, SessionId(created.payload.jsonObject["id"]!!.jsonPrimitive.content))).ok)
                }
                answers(management = true, link = true) { ask ->
                    assertEquals(WireError(WireErrorCode.Forbidden, "Execution link does not allow this operation"), ask(ChatOperations.Send, SendParams(agent, text = "hi")).error)
                }
                assertEquals(setOf(Retry.Never), listOf(SessionOperations.Create, ChatOperations.Send).map { it.retry }.toSet())
                assertTrue(SessionError.Invalid("x").code in SessionError.descriptor.codes)
            }
        }

        test("declared voice errors reach the client with their code and message") {
            with(it) {
                answers(management = true) { ask ->
                    assertEquals(WireError(WireErrorCode.Unavailable, "Downloaded voice models are unavailable on this Server"), ask(VoiceOperations.Download, "whisper-tiny").error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Downloaded voice models are unavailable on this Server"), ask(VoiceOperations.Language, "en").error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Server transcription is not configured"), ask(VoiceOperations.Transcribe, TranscribeParams("AA==")).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Server synthesis is not configured"), ask(VoiceOperations.Synthesize, SynthesizeParams("Hi")).error)
                    assertEquals(WireError(WireErrorCode.Unavailable, "Live voice is unavailable or disabled on this Server"), ask(VoiceOperations.CallStart, LiveCallParams(AgentId("test"), SessionId("s"), "offer")).error)
                }
                answers(management = true, fixture = RuntimeFixture(plugins = listOf(voicePlugin(VoiceOfTest())))) { ask ->
                    assertEquals(WireError(WireErrorCode.NotFound, "No voice model 'nope'"), ask(VoiceOperations.Download, "nope").error)
                    assertEquals(WireError(WireErrorCode.NotFound, "No voice model 'nope'"), ask(VoiceOperations.Remove, "nope").error)
                    assertEquals(WireError(WireErrorCode.Conflict, "A download is already active"), ask(VoiceOperations.Download, "whisper-tiny").error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Download this model first"), ask(VoiceOperations.Select, VoiceSelection(VoiceModelKind.Transcription, "whisper-tiny")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Unsupported language"), ask(VoiceOperations.Language, "xx").error)
                }
            }
        }

        test("declared attachment and surface errors reach the client with their code and message") {
            with(it) {
                answers(management = false) { ask ->
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Unsupported file type: note.xyz"), ask(AttachmentOperations.Upload, UploadAttachmentParams("note.xyz", "AA==")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "Attachment is no longer available"), ask(AttachmentOperations.Get, AttachmentRef("00000000-0000-0000-0000-000000000000")).error)
                    assertEquals(WireError(WireErrorCode.NotFound, "Attachment is no longer available"), ask(AttachmentOperations.Get, AttachmentRef("nope")).error)
                    assertEquals(WireError(WireErrorCode.InvalidParams, "Use an HTTP(S) image URL without credentials"), ask(SurfaceOperations.Image, SurfaceImageParams("https://user:pw@example.com/a.png")).error)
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
                    assertEquals(WireErrorCode.InvalidParams, ask(RawRequest(Probes.Find.name, Int.serializer(), Unit.serializer()), 1).error?.code)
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
