@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.app.ConnectCardTestFixture.ScriptedBrowser

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.session.*
import kinuvo.app.navigation.*

import androidx.lifecycle.ViewModelStore
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.mcp.*
import kinuvo.protocol.model.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.*
import java.util.concurrent.Executors
import kotlin.test.*

/** [SessionViewModel.connect]/[SessionViewModel.completeConnect]/[SessionViewModel.skipConnect] driving an `mcp_login` Connect card. */

private class ConnectCardTestFixture {
    val main = AgentInfo(AgentId("main"), "Main", "native")
    val interaction = PendingInteraction.Connect(InteractionId("x1"), ToolCallId("c1"), AgentId("main"), "linear", site = "linear.app")

    class ScriptedBrowser : OAuthBrowser {
        override val redirect = McpRedirect.Loopback
        var callback: String? = null
        var opened: String? = null
        override suspend fun signIn(url: String): String? { opened = url; return callback }
    }

    fun withServer(snapshot: LiveState, block: suspend (ConnectedServer, Script, ScriptedBrowser) -> Unit) = runBlocking {
        val script = Script(snapshot)
        var stage = "starting"
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { mainDispatcher ->
            Dispatchers.setMain(mainDispatcher)
            try {
                withContext(mainDispatcher) {
                    try {
                        withTimeout(15_000) {
                            val reader = object : DeviceReader {
                                override val kinds = emptyList<String>()
                                override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                                override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                            }
                            val owner = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
                            val client = KinuvoClient("local:test", "test", connection = { script })
                            owner.open(client, "local:test")
                            client.connect()
                            owner.activate()
                            stage = "waiting for the harness catalog"
                            owner.harnesses.state.first { it.catalog != null }
                            stage = "running the test"
                            try { block(owner, script, ScriptedBrowser()) } finally {
                                stage = "closing the Server"
                                val job = owner.scope.coroutineContext.job
                                owner.close()
                                job.join()
                            }
                        }
                    } catch (e: TimeoutCancellationException) {
                        throw AssertionError("Timed out $stage; requests seen: ${script.methods}", e)
                    }
                }
            } finally { Dispatchers.resetMain() }
        }
    }

    inner class Script(private val snapshot: LiveState) : FrameConnection {
        private val frames = Channel<Frame>(Channel.UNLIMITED)
        override val incoming = frames.receiveAsFlow()
        val logins = mutableListOf<McpLoginParams>()
        val completions = mutableListOf<String>()
        val answered = Channel<Unit>(Channel.UNLIMITED)
        val respondedConnected = mutableListOf<Boolean>()
        var loginError: String? = null
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun send(frame: Frame) {
            val request = frame as Frame.Request
            methods += request.method
            when (request.method) {
                Api.Connect.name -> reply(request, Api.Connect, ConnectResult("token", "test", capabilities = ServerCapabilities("test"), management = true))
                DeviceOperations.Presence.name -> reply(request, DeviceOperations.Presence, Unit)
                AgentOperations.List.name -> reply(request, AgentOperations.List, listOf(main))
                ProviderOperations.Models.name -> reply(request, ProviderOperations.Models, ModelsCatalog())
                ExecutionOperations.Catalog.name -> reply(request, ExecutionOperations.Catalog, kinuvo.protocol.execution.ExecutionCatalog(emptyList(), emptyList()))
                SessionOperations.Get.name -> reply(request, SessionOperations.Get, SessionInfo(SessionId("s1"), AgentId("main"), "Connect a service"))
                SessionOperations.Capabilities.name -> reply(request, SessionOperations.Capabilities, SessionCapabilities(0, ServerCapabilities("test", features = setOf(ServerFeature.Attachments)), attachments = mapOf("text/plain" to CapabilityState())))
                SessionOperations.Subscribe.name -> {
                    reply(request, SessionOperations.Subscribe, Unit)
                    event(Api.Update, SessionUpdate(AgentId("main"), SessionId("s1"), SessionChange.Snapshot(SessionSnapshot(0, 0, emptyList(), snapshot))))
                }
                McpOperations.Login.name -> {
                    val params = ProtocolJson.decodeFromJsonElement(McpOperations.Login.params, request.params)
                    logins += params
                    val error = loginError
                    if (error != null) frames.send(Frame.Response(request.id, false, error = WireError(WireErrorCode.Internal, error)))
                    else reply(request, McpOperations.Login, McpLogin("https://mcp.example.com/authorize?state=s1"))
                }
                McpOperations.LoginComplete.name -> {
                    completions += ProtocolJson.decodeFromJsonElement(McpOperations.LoginComplete.params, request.params).callbackUrl
                    reply(request, McpOperations.LoginComplete, McpServerInfo("linear", url = "https://mcp.example.com/sse"))
                }
                SessionOperations.Respond.name -> {
                    val params = ProtocolJson.decodeFromJsonElement(SessionOperations.Respond.params, request.params)
                    (params.answer as? InteractionAnswer.Connect)?.let { respondedConnected += it.connected }
                    reply(request, SessionOperations.Respond, true)
                    answered.send(Unit)
                }
                else -> frames.send(Frame.Response(request.id, false, error = WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
            }
        }
        suspend fun <T> event(type: EventType<T>, payload: T) = frames.send(Frame.Event(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload), 1))
        private suspend fun <P, R> reply(request: Frame.Request, method: RequestType<P, R>, result: R) {
            frames.send(Frame.Response(request.id, true, ProtocolJson.encodeToJsonElement(method.result, result)))
        }
        override suspend fun close() = Unit
    }
}

val ConnectCardTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ConnectCardTestFixture() } asContextForEach {
        test("connect runs o auth and answers connected") {
            with(it) {
                withServer(LiveState(pending = listOf(interaction))) { owner, script, browser ->
                    browser.callback = "http://localhost:33418/callback?code=ok"
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("main"), SessionId("s1")), browser = browser)
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            vm.state.first { it.pending.isNotEmpty() }
                            vm.connect(interaction)
                            withTimeout(5_000) { script.answered.receive(); vm.state.first { it.connecting.isEmpty() } }
                            assertEquals(listOf(true), script.respondedConnected)
                            assertEquals("linear", script.logins.single().name)
                            assertEquals("http://localhost:33418/callback?code=ok", script.completions.single())
                            assertTrue(browser.opened != null)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("awaiting paste then complete connect finishes") {
            with(it) {
                withServer(LiveState(pending = listOf(interaction))) { owner, script, browser ->
                    browser.callback = null
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("main"), SessionId("s1")), browser = browser)
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            vm.state.first { it.pending.isNotEmpty() }
                            vm.connect(interaction)
                            vm.state.first { it.connecting[interaction.id] is ConnectState.AwaitingPaste }
                            vm.completeConnect(interaction, "localhost:33418/callback?code=pasted")
                            vm.state.first { it.connecting.isEmpty() }
                            assertEquals(listOf(true), script.respondedConnected)
                            assertEquals("http://localhost:33418/callback?code=pasted", script.completions.single())
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("skip declines without any o auth call") {
            with(it) {
                withServer(LiveState(pending = listOf(interaction))) { owner, script, browser ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("main"), SessionId("s1")), browser = browser)
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            vm.state.first { it.pending.isNotEmpty() }
                            vm.skipConnect(interaction)
                            withTimeout(5_000) { script.answered.receive() }
                            assertEquals(listOf(false), script.respondedConnected)
                            assertTrue(script.logins.isEmpty())
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("failed login shows an error") {
            with(it) {
                withServer(LiveState(pending = listOf(interaction))) { owner, script, browser ->
                    script.loginError = "Discovery failed"
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("main"), SessionId("s1")), browser = browser)
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            vm.state.first { it.pending.isNotEmpty() }
                            vm.connect(interaction)
                            val failed = vm.state.first { it.connecting[interaction.id] is ConnectState.Failed }.connecting[interaction.id] as ConnectState.Failed
                            assertEquals("Discovery failed", failed.message)
                            assertTrue(script.respondedConnected.isEmpty())
                        } finally { clearAndJoin() }
                    }
                }
            }
        }
    }
}
