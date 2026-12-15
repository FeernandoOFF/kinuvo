@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.operation.Event

import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.provider.ProviderOperations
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
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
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
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.*
import java.util.concurrent.Executors
import kotlin.test.*

/** After answering one of several interactions, [SessionViewModel] offers the next one that still needs an answer. */

private class StagedInteractionsTestFixture {
    val main = AgentInfo(AgentId("main"), "Main", "native")
    fun approval(id: String) = PendingInteraction.Approval(InteractionId(id), ToolCallId("c-$id"), "deploy", "{}", null, Risk.High, null, false)
    fun SessionState.shownRequest() = pendingRequests(items, pending, staged).first().id
    val first = approval("a1")
    val second = approval("a2")

    fun withServer(snapshot: LiveState, block: suspend (ConnectedServer, Script) -> Unit) = runBlocking {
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
                            val client = KinuvoClient("local:test", "test", transport = DirectTransport(script, "", backgroundScoped = true))
                            owner.open(client, "local:test")
                            client.connect()
                            owner.activate()
                            stage = "waiting for the harness catalog"
                            owner.harnesses.state.first { it.catalog != null }
                            stage = "running the test"
                            try { block(owner, script) } finally {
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

    inner class Script(private val snapshot: LiveState) : ScriptRuntime() {

        val answered = Channel<Unit>(Channel.UNLIMITED)
        val responded = mutableListOf<InteractionId>()
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun handle(request: ScriptRequest) {
            methods += request.method
            when (request.method) {
                ConnectionOperations.Connect.name -> reply(request, ConnectionOperations.Connect, ConnectResult("token", "test", capabilities = ServerCapabilities("test"), management = true))
                DeviceOperations.Presence.name -> reply(request, DeviceOperations.Presence, Unit)
                AgentOperations.List.name -> reply(request, AgentOperations.List, listOf(main))
                ProviderOperations.Models.name -> reply(request, ProviderOperations.Models, ModelsCatalog())
                ExecutionOperations.Catalog.name -> reply(request, ExecutionOperations.Catalog, kinuvo.protocol.execution.ExecutionCatalog(emptyList(), emptyList()))
                SessionOperations.Get.name -> reply(request, SessionOperations.Get, SessionInfo(SessionId("s1"), AgentId("main"), "Connect a service"))
                SessionOperations.Capabilities.name -> reply(request, SessionOperations.Capabilities, SessionCapabilities(0, ServerCapabilities("test", features = setOf(ServerFeature.Attachments)), attachments = mapOf("text/plain" to CapabilityState())))
                SessionOperations.Subscribe.name -> {
                    reply(request, SessionOperations.Subscribe, Unit)
                    event(SessionOperations.Updates, SessionUpdate(AgentId("main"), SessionId("s1"), SessionChange.Snapshot(SessionSnapshot(0, 0, emptyList(), snapshot))))
                }
                SessionOperations.Respond.name -> {
                    val params = ProtocolJson.decodeFromJsonElement(SessionOperations.Respond.params, request.params)
                    responded += params.requestId
                    answered.send(Unit)
                    reply(request, SessionOperations.Respond, true)
                    event(SessionOperations.Updates, SessionUpdate(AgentId("main"), SessionId("s1"), SessionChange.Item(AgentEvent.InteractionStaged(params.requestId))))
                }
                else -> request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
            }
        }
        suspend fun <T> event(type: Event<T>, payload: T) = frames.send(ServerEvent(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload)))
        private suspend fun <P, R> reply(request: ScriptRequest, method: RequestType<P, R>, result: R) {
            request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(method.result, result)))
        }
        override suspend fun close() = Unit
    }
}

val StagedInteractionsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { StagedInteractionsTestFixture() } asContextForEach {
        test("the next approval is shown once the first is staged") {
            with(it) {
                withServer(LiveState(pending = listOf(first, second))) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("main"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            vm.state.first { it.pending.size == 2 }
                            vm.respond(first.id, ApprovalDecision.AllowOnce)
                            vm.state.first { first.id in it.staged }
                            assertEquals(second.id, vm.state.value.shownRequest())
                            vm.respond(second.id, ApprovalDecision.AllowOnce)
                            withTimeout(5_000) { repeat(2) { script.answered.receive() } }
                            assertEquals(listOf(first.id, second.id), script.responded)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("a snapshot with staged answers offers the others") {
            with(it) {
                withServer(LiveState(pending = listOf(first, second), staged = setOf(first.id))) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("main"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            vm.state.first { it.pending.size == 2 }
                            assertEquals(second.id, vm.state.value.shownRequest())
                            vm.respond(second.id, ApprovalDecision.AllowOnce)
                            withTimeout(5_000) { script.answered.receive() }
                            assertEquals(listOf(second.id), script.responded)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("an answer targets the card it came from not the first pending one") {
            with(it) {
                withServer(LiveState(pending = listOf(first, second))) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("main"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            vm.state.first { it.pending.size == 2 }
                            vm.respond(second.id, ApprovalDecision.AllowOnce)
                            withTimeout(5_000) { script.answered.receive() }
                            assertEquals(listOf(second.id), script.responded)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }
    }
}
