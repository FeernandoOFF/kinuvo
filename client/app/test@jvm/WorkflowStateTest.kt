@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.lifecycle.ViewModelStore
import kinuvo.protocol.Frame
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.connection.ConnectResult
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.FrameConnection
import kinuvo.client.KinuvoClient
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.team.NewTeamViewModel
import kinuvo.app.workflow.*
import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.team.TeamSpec
import kinuvo.protocol.workflow.*
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.concurrent.Executors
import kotlin.test.*

private class WorkflowStateTestFixture {
    val agent = AgentId("first")
    val seed = Workflow(WorkflowId("w1"), "Flow", listOf(WorkflowStep.AgentTurn(StepId("step-1"), agent, "go")))

    fun withServer(block: suspend (ConnectedServer, kotlinx.coroutines.CoroutineScope) -> Unit) = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            try { withContext(main) { withTimeout(15000) {
                TestServer.start(script = { reply("ok") }, scenario = { agent("first"); agent("second") }).use { server ->
                    val reader = object : DeviceReader {
                        override val kinds = emptyList<String>()
                        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                        override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                    }
                    val owner = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
                    try {
                        val client = server.client(token = server.auth.sessionToken())
                        owner.open(client, "local:test"); client.connect(); owner.activate()
                        client.call(WorkflowOperations.Create, seed)
                        block(owner, this)
                    } finally { owner.close() }
                }
            } } } finally { Dispatchers.resetMain() }
        }
    }
}

val WorkflowStateTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { WorkflowStateTestFixture() } asContextForEach {
        test("page changes replace only the graph and discard reloads the page") {
            with(it) {
                withServer { owner, _ ->
                    val stores = ViewModelStore()
                    try {
                        val vm = WorkflowViewModel(owner.workflows, seed.id).also { stores.put("w", it) }
                        vm.state.first { it.draft != null }
                        assertFalse(vm.state.value.dirty)
                        vm.edit(vm.state.value.draft!!.copy(name = "Renamed", agentId = AgentId("second")))
                        val tool = WorkflowStep.Tool(StepId("t"), "echo", buildJsonObject { put("a", "{{steps.step-1.output}}") }, Position(3f, 4f))
                        val edited = seed.copy(name = "Stale", agentId = null, steps = seed.steps + tool, edges = listOf(WorkflowEdge(StepId("step-1"), tool.id)))
                        vm.graphChanged(edited)
                        val draft = vm.state.value.draft!!
                        assertEquals(edited.steps, draft.steps)
                        assertEquals(edited.edges, draft.edges)
                        assertEquals("Renamed", draft.name)
                        assertEquals(AgentId("second"), draft.agentId)
                        assertTrue(vm.state.value.dirty)
                        assertEquals(0, vm.state.value.generation)
                        vm.discard()
                        assertFalse(vm.state.value.dirty)
                        assertEquals(vm.state.value.workflow, vm.state.value.draft)
                        assertEquals(1, vm.state.value.generation)
                    } finally { stores.clear() }
                }
            }
        }

        test("moving a step saves its place without making the draft dirty") {
            with(it) {
                withServer { owner, _ ->
                    val stores = ViewModelStore()
                    try {
                        val vm = WorkflowViewModel(owner.workflows, seed.id).also { stores.put("w", it) }
                        vm.state.first { it.draft != null }
                        vm.edit(vm.state.value.draft!!.copy(name = "Renamed"))
                        val moved = seed.copy(steps = seed.steps.map { it.placed(Position(30f, 40f)) })
                        vm.graphChanged(moved)
                        vm.state.first { it.workflow?.steps == moved.steps }
                        val state = vm.state.value
                        assertEquals("Flow", state.workflow!!.name)
                        assertEquals("Renamed", state.draft!!.name)
                        assertEquals(moved.steps, state.draft!!.steps)
                        assertEquals(0, state.generation)
                        assertTrue(state.dirty)
                        vm.discard()
                        assertFalse(vm.state.value.dirty)
                        vm.graphChanged(seed.copy(steps = seed.steps.map { it.placed(Position(1f, 2f)) }))
                        assertFalse(vm.state.value.dirty)
                        vm.state.first { it.workflow?.steps?.single()?.position == Position(1f, 2f) }
                        assertFalse(vm.state.value.dirty)
                    } finally { stores.clear() }
                }
            }
        }

        test("save survives an older refresh without a change event", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val dispatcher = StandardTestDispatcher(testScheduler)
                    Dispatchers.setMain(dispatcher)
                    val frames = Channel<Frame>(Channel.UNLIMITED)
                    var history: Frame.Request? = null
                    val renamed = seed.copy(name = "Renamed")
                    val transport = object : FrameConnection {
                        override val incoming = frames.receiveAsFlow()
                        override suspend fun send(frame: Frame) {
                            val request = frame as Frame.Request
                            val result = when (request.method) {
                                Api.Connect.name -> ProtocolJson.encodeToJsonElement(Api.Connect.result,
                                    ConnectResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                                WorkflowOperations.List.name -> ProtocolJson.encodeToJsonElement(WorkflowOperations.List.result, listOf(seed))
                                WorkflowOperations.Runs.name -> { history = request; return }
                                WorkflowOperations.Update.name -> ProtocolJson.encodeToJsonElement(WorkflowOperations.Update.result, renamed)
                                else -> buildJsonObject {}
                            }
                            frames.send(Frame.Response(request.id, true, result))
                        }
                        override suspend fun close() { frames.close() }
                    }
                    val client = KinuvoClient("local:test", "test", connection = { transport }, dispatcher = dispatcher)
                    val reader = object : DeviceReader {
                        override val kinds = emptyList<String>()
                        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                        override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                    }
                    val owner = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
                    try {
                        owner.open(client, "local:test")
                        client.connect()
                        owner.workflows.load(seed.id)
                        runCurrent()
                        assertNotNull(history)
                        owner.workflows.save(renamed)
                        assertEquals(renamed, owner.workflows.state.value.workflows.single())
                        frames.send(Frame.Response(history!!.id, true,
                            ProtocolJson.encodeToJsonElement(WorkflowOperations.Runs.result, emptyList())))
                        runCurrent()
                        assertFalse(owner.workflows.state.value.loading)
                        assertEquals(renamed, owner.workflows.state.value.workflows.single())
                    } finally {
                        owner.close()
                        runCurrent()
                        Dispatchers.resetMain()
                    }
                }
            }
        }

        test("saved draft becomes the workflow") {
            with(it) {
                withServer { owner, _ ->
                    val stores = ViewModelStore()
                    try {
                        val vm = WorkflowViewModel(owner.workflows, seed.id).also { stores.put("w", it) }
                        vm.state.first { it.draft != null }
                        vm.edit(vm.state.value.draft!!.copy(name = "Renamed"))
                        assertTrue(vm.state.value.dirty)
                        vm.save()
                        vm.state.first { it.workflow?.name == "Renamed" && !it.dirty && !it.saving }
                    } finally { stores.clear() }
                }
            }
        }

        test("team creation failure is shown and success reports the id") {
            with(it) {
                withServer { owner, _ ->
                    val stores = ViewModelStore()
                    try {
                        val vm = NewTeamViewModel(owner.teams).also { stores.put("t", it) }
                        var created: Any? = null
                        vm.create(TeamSpec("Empty", emptyList())) { created = it }
                        vm.state.first { it.error != null }
                        assertNull(created)
                        val ok = CompletableDeferred<Any>()
                        vm.create(TeamSpec("Work", listOf(agent, AgentId("second")))) { ok.complete(it) }
                        assertNotNull(ok.await())
                    } finally { stores.clear() }
                }
            }
        }
    }
}
