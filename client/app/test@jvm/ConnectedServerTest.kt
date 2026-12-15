@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.operation.Event

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.mcp.McpOperations
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.app.ConnectedServerTestFixture.Script
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.session.*
import kinuvo.app.agent.*
import kinuvo.app.settings.*
import kinuvo.app.board.*
import kinuvo.app.navigation.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.board.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.model.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.Interrupt
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.skill.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

private class ConnectedServerTestFixture {
    val serverJobs = mutableListOf<Job>()
    val stores = mutableListOf<ViewModelStore>()
    fun store() = ViewModelStore().also(stores::add)

    lateinit var dispatcher: CoroutineDispatcher
    private lateinit var scope: TestScope

    suspend fun withOwner(scope: TestScope, prefs: Preferences = MemoryPreferences(), block: suspend (ConnectedServer, MutableList<Notice>, DeviceAccess) -> Unit) {
        this.scope = scope
        dispatcher = StandardTestDispatcher(scope.testScheduler)
        Dispatchers.setMain(dispatcher)
        try { own(prefs, block) } finally { Dispatchers.resetMain() }
    }

    private suspend fun own(prefs: Preferences, block: suspend (ConnectedServer, MutableList<Notice>, DeviceAccess) -> Unit) {
        val reader = object : DeviceReader {
            override val kinds = emptyList<String>()
            override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
            override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
        }
        val notices = mutableListOf<Notice>()
        val access = DeviceAccess(prefs, reader)
        val owner = ConnectedServer(Notifications(listOf(Notifier { notices += it })), access, prefs = prefs)
        try { block(owner, notices, access) } finally {
            stores.forEach { it.clearAndJoin() }
            serverJobs += owner.scope.coroutineContext.job
            owner.close()
            serverJobs.forEach { it.join() }
        }
    }

    suspend fun connect(owner: ConnectedServer, script: Script) {
        val client = KinuvoClient("local:test", "test", dispatcher = dispatcher,
            transport = DirectTransport(script, "", backgroundScoped = true, dispatcher = dispatcher))
        owner.open(client, "local:test")
        serverJobs += owner.scope.coroutineContext.job
        client.connect()
        owner.activate()
        scope.runCurrent()
    }

    class Script(
        private val name: String,
        private val capabilities: SessionCapabilities? = null,
        private val serverId: String = "test",
        private val serverFeatures: Set<ServerFeature> = emptySet(),
        private val broadcastSessionUpdates: Boolean = true,
    ) : ScriptRuntime() {

        private val held = ConcurrentHashMap<String, Boolean>()
        private val ignored = ConcurrentHashMap.newKeySet<String>()
        val modelsLoaded = Channel<Unit>(Channel.UNLIMITED)
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val requests = java.util.concurrent.CopyOnWriteArrayList<ScriptRequest>()
        val blocked = Channel<ScriptRequest>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Boolean>()
        val caughtUp = CompletableDeferred<Unit>()
        val inboxUpdates = Channel<UpdateSessionParams>(Channel.UNLIMITED)
        val presences = Channel<PresenceParams>(Channel.UNLIMITED)
        var sessionInfo = SessionInfo(SessionId("session"), AgentId("agent"), name)
        var olderSession: SessionInfo? = null
        var after: Int? = null
        fun hold(method: String, error: Boolean = false) { held[method] = error }
        fun ignore(method: String) { ignored += method }
        fun disconnect() { frames.close() }

        override suspend fun handle(request: ScriptRequest) {
            calls += request.method
            requests += request
            if (request.method in ignored) { blocked.send(request); return }
            held[request.method]?.let { error ->
                blocked.send(request)
                try {
                    withContext(NonCancellable) {
                        release.await()
                        if (error) error("Late A error")
                        respond(request)
                    }
                } finally { finished.complete(Unit) }
                return
            }
            respond(request)
        }

        private suspend fun respond(request: ScriptRequest) {
            when (request.method) {
                ConnectionOperations.Connect.name -> reply(request, ConnectionOperations.Connect, ConnectResult("token", name, capabilities = ServerCapabilities(serverId, serverFeatures), management = true))
                DeviceOperations.Presence.name -> {
                    presences.send(ProtocolJson.decodeFromJsonElement(DeviceOperations.Presence.params, request.params))
                    reply(request, DeviceOperations.Presence, Unit)
                }
                AgentOperations.List.name -> reply(request, AgentOperations.List, listOf(AgentInfo(AgentId("agent"), name, "none")))
                ProviderOperations.Models.name -> { reply(request, ProviderOperations.Models, ModelsCatalog()); modelsLoaded.send(Unit) }
                SessionOperations.Capabilities.name -> if (capabilities != null) reply(request, SessionOperations.Capabilities, capabilities)
                    else request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
                ProviderOperations.List.name -> reply(request, ProviderOperations.List, emptyList())
                TaskOperations.Lists.name -> reply(request, TaskOperations.Lists, listOf(TaskListInfo("list", "List")))
                TaskOperations.List.name -> reply(request, TaskOperations.List, listOf(TaskInfo("task", "list", "List", name)))
                TaskOperations.Create.name -> reply(request, TaskOperations.Create, TaskInfo("new", "list", "List", name))
                TaskOperations.Update.name -> reply(request, TaskOperations.Update, TaskInfo("task", "list", "List", name))
                SessionOperations.List.name -> {
                    val params = ProtocolJson.decodeFromJsonElement(SessionOperations.List.params, request.params)
                    val page = if (params.before == null)
                        SessionPage(listOf(sessionInfo), true, settledCount = listOfNotNull(sessionInfo, olderSession).count { it.settled && !it.favorite && it.inChats })
                    else SessionPage(listOfNotNull(olderSession), false)
                    reply(request, SessionOperations.List, page)
                }
                SessionOperations.Get.name -> if (ServerFeature.SessionInbox in serverFeatures) reply(request, SessionOperations.Get, sessionInfo)
                    else request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
                SessionOperations.Update.name -> {
                    val params = ProtocolJson.decodeFromJsonElement(SessionOperations.Update.params, request.params)
                    sessionInfo = sessionInfo.copy(settled = params.settled ?: sessionInfo.settled, unread = sessionInfo.unread && params.seen != true)
                    if (broadcastSessionUpdates) event(SessionOperations.SessionChanged, sessionInfo)
                    reply(request, SessionOperations.Update, sessionInfo)
                    inboxUpdates.send(params)
                }
                ChatOperations.Send.name -> reply(request, ChatOperations.Send, SendResult(SessionId("new"), RunId("run"), "message"))
                SessionOperations.Create.name -> reply(request, SessionOperations.Create, SessionInfo(SessionId("new"), AgentId("agent"), name))
                AgentOperations.Get.name -> reply(request, AgentOperations.Get, details())
                AgentOperations.Update.name -> reply(request, AgentOperations.Update, details())
                SkillOperations.Save.name -> reply(request, SkillOperations.Save, SkillInfo("skill", "", scope = ConfigScope.Agent))
                SkillOperations.List.name -> reply(request, SkillOperations.List, emptyList())
                McpOperations.List.name -> reply(request, McpOperations.List, emptyList())
                SessionOperations.History.name -> reply(request, SessionOperations.History, listOf(SessionChange.Entry(19, SessionEntry.UserMessage(name))))
                SessionOperations.Subscribe.name -> {
                    val params = ProtocolJson.decodeFromJsonElement(SessionOperations.Subscribe.params, request.params)
                    after = params.after
                    val snapshot = if (params.after == null) SessionSnapshot(20, 21, listOf(SessionEntry.UserMessage(name)), LiveState())
                        else SessionSnapshot(params.after!!, params.after!!, emptyList(), LiveState())
                    event(SessionOperations.Updates, SessionUpdate(AgentId("agent"), SessionId("session"), SessionChange.Snapshot(snapshot)))
                    reply(request, SessionOperations.Subscribe, Unit)
                    caughtUp.complete(Unit)
                }
                else -> request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
            }
        }

        private fun details() = AgentDetails(AgentInfo(AgentId("agent"), name, "none"), AgentSettings("model", "medium", "default", "none"), "", "")
        private suspend fun <P, R> reply(request: ScriptRequest, method: RequestType<P, R>, result: R) {
            request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(method.result, result)))
        }
        suspend fun <T> event(type: Event<T>, payload: T) {
            frames.send(ServerEvent(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload)))
        }
        override suspend fun close() { closed.complete(true) }
    }
}

val ConnectedServerTest by testSuite(testConfig = TestConfig.testScope(true)) {
    testFixture { ConnectedServerTestFixture() } asContextForEach {
        test("settled sessions persist per server and return on activity") {
            with(it) {
                val prefs = MemoryPreferences()
                val agent = AgentId("agent")
                val session = SessionId("session")
                withOwner(it.testScope, prefs) { owner, _, _ ->
                    connect(owner, Script("A"))
                    owner.sessions.settle(session, settled = true)
                    assertEquals(setOf(session), owner.sessions.state.value.settled)
                    owner.sessions.settle(session, settled = false)
                    assertTrue(owner.sessions.state.value.settled.isEmpty())
                    owner.sessions.settle(session, settled = true)
                    connect(owner, Script("B", serverId = "other"))
                    assertTrue(owner.sessions.state.value.settled.isEmpty())
                }
                withOwner(it.testScope, prefs) { owner, _, _ ->
                    val script = Script("A")
                    val sessions = owner.sessions
                    val client = KinuvoClient("local:test", "test", dispatcher = dispatcher, transport = DirectTransport(script, "", backgroundScoped = true, dispatcher = dispatcher))
                    owner.open(client, "local:test", serverId = "test")
                    owner.restore(Snapshot(syncedAt = 1))
                    assertEquals(setOf(session), sessions.state.value.settled)
                    serverJobs += owner.scope.coroutineContext.job
                    client.connect()
                    owner.activate()
                    sessions.loadSessions(agent).join()
                    val info = sessions.state.value.lists.getValue(agent).sessions.single()
                    assertEquals(1, sessions.state.value.lists.getValue(agent).settledCount)
                    script.event(SessionOperations.SessionChanged, info.copy(status = SessionStatus.Running))
                    sessions.state.first { it.lists[agent]?.sessions?.single()?.status == SessionStatus.Running }
                    assertTrue(sessions.state.value.settled.isEmpty())
                    assertEquals(0, sessions.state.value.lists.getValue(agent).settledCount)

                    sessions.settle(session, settled = true)
                    script.event(SessionOperations.SessionChanged, info.copy(status = SessionStatus.Waiting))
                    sessions.state.first { it.lists[agent]?.sessions?.single()?.status == SessionStatus.Waiting }
                    assertTrue(sessions.state.value.settled.isEmpty())

                    sessions.settle(session, settled = true)
                    script.event(SessionOperations.SessionChanged, info)
                    assertTrue(sessions.state.first { session in it.finished }.settled.isEmpty())

                    sessions.settle(session, settled = true)
                    sessions.send(agent, session, "Follow up")
                    assertTrue(sessions.state.value.settled.isEmpty())
                    connect(owner, Script("A"))
                    assertTrue(sessions.state.value.settled.isEmpty())
                }
            }
        }

        test("server inbox syncs settled and unread") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("A", serverFeatures = setOf(ServerFeature.SessionInbox))
                    connect(owner, script)
                    val sessions = owner.sessions
                    val agent = script.sessionInfo.agentId
                    val id = script.sessionInfo.id
                    script.olderSession = SessionInfo(SessionId("older"), agent, "Older", settled = true)
                    script.sessionInfo = script.sessionInfo.copy(unread = true)
                    sessions.loadSessions(agent).join()
                    assertEquals(setOf(id), sessions.state.value.finished)
                    assertEquals(1, sessions.state.value.lists.getValue(agent).settledCount)

                    sessions.settle(id, settled = true)
                    assertEquals(setOf(id), sessions.state.value.settled)
                    assertEquals(UpdateSessionParams(agent, id, settled = true), script.inboxUpdates.receive())
                    sessions.state.first { it.lists[agent]?.settledCount == 2 && it.lists[agent]?.sessions?.single()?.settled == true }

                    sessions.view(agent, id).join()
                    assertEquals(UpdateSessionParams(agent, id, seen = true), script.inboxUpdates.receive())
                    sessions.state.first { it.lists[agent]?.sessions?.single()?.unread == false }
                    assertTrue(sessions.state.value.finished.isEmpty())

                    requireNotNull(owner.client).setActive(false)
                    script.sessionInfo = script.sessionInfo.copy(settled = false, unread = true)
                    script.event(SessionOperations.SessionChanged, script.sessionInfo)
                    sessions.state.first { id in it.finished && id !in it.settled && it.lists[agent]?.settledCount == 1 }
                    assertTrue(script.inboxUpdates.tryReceive().isFailure)
                    requireNotNull(owner.client).setActive(true)
                    assertEquals(UpdateSessionParams(agent, id, seen = true), script.inboxUpdates.receive())
                    sessions.state.first { it.lists[agent]?.sessions?.single()?.unread == false }
                    assertTrue(sessions.state.value.finished.isEmpty())
                }
            }
        }

        test("older page does not double count a settle already included on reconnect") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val features = setOf(ServerFeature.SessionInbox)
                    val first = Script("A", serverFeatures = features)
                    val second = Script("Reconnected", serverFeatures = features)
                    val agent = first.sessionInfo.agentId
                    val older = SessionInfo(SessionId("older"), agent, "Older")
                    val settled = older.copy(settled = true)
                    first.olderSession = older
                    second.olderSession = settled
                    val sockets = Channel<Script>(Channel.UNLIMITED)
                    sockets.send(first); sockets.send(second)
                    val client = KinuvoClient("local:test", "test", dispatcher = dispatcher, transport = scriptTransport(dispatcher) { sockets.receive() })
                    owner.open(client, "local:test")
                    client.connect()
                    owner.activate()
                    val sessions = owner.sessions
                    sessions.loadSessions(agent).join()
                    sessions.loadSessions(agent, more = true).join()
                    assertEquals(0, sessions.state.value.lists.getValue(agent).settledCount)
                    assertTrue(older in sessions.state.value.lists.getValue(agent).sessions)

                    first.disconnect()
                    sessions.state.first {
                        val list = it.lists[agent]
                        list?.settledCount == 1 && list.sessions == listOf(second.sessionInfo)
                    }
                    sessions.loadSessions(agent, more = true).join()
                    val list = sessions.state.value.lists.getValue(agent)
                    assertFalse(list.hasMore)
                    assertTrue(settled in list.sessions)
                    assertEquals(1, list.settledCount)

                    val favorite = settled.copy(favorite = true)
                    second.olderSession = favorite
                    second.event(SessionOperations.SessionChanged, favorite)
                    sessions.state.first { it.lists[agent]?.settledCount == 0 }
                    assertTrue(older.id in sessions.state.value.settled)
                }
            }
        }

        test("settling refreshes only the total from the first page") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("A", serverFeatures = setOf(ServerFeature.SessionInbox), broadcastSessionUpdates = false)
                    val agent = script.sessionInfo.agentId
                    val id = script.sessionInfo.id
                    script.olderSession = SessionInfo(SessionId("older"), agent, "Older")
                    connect(owner, script)
                    val sessions = owner.sessions
                    sessions.loadSessions(agent).join()
                    sessions.loadSessions(agent, more = true).join()
                    val loaded = sessions.state.value.lists.getValue(agent)
                    script.hold(SessionOperations.List.name)

                    sessions.settle(id, settled = true)
                    assertTrue(id in sessions.state.value.settled)
                    val request = script.blocked.receive()
                    assertEquals(SessionsParams(agent, limit = 1), ProtocolJson.decodeFromJsonElement(SessionOperations.List.params, request.params))
                    assertEquals(loaded, sessions.state.value.lists.getValue(agent))
                    script.release.complete(Unit)
                    val refreshed = sessions.state.first { it.lists[agent]?.settledCount == 1 }.lists.getValue(agent)
                    assertEquals(loaded.copy(settledCount = 1), refreshed)
                }
            }
        }

        test("restores the server settled count before connecting") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("A")
                    val agent = script.sessionInfo.agentId
                    owner.open(KinuvoClient("local:test", "test", dispatcher = dispatcher, transport = DirectTransport(script, "", backgroundScoped = true, dispatcher = dispatcher)), "local:test", serverId = "test")
                    owner.restore(Snapshot(syncedAt = 1, capabilities = ServerCapabilities("test", setOf(ServerFeature.SessionInbox)),
                        lists = mapOf(agent to SessionList(listOf(script.sessionInfo), hasMore = true, settledCount = 1))))
                    assertEquals(1, owner.sessions.state.value.lists.getValue(agent).settledCount)
                }
            }
        }

        test("presence follows viewed session and foreground") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("A", serverFeatures = setOf(ServerFeature.SessionInbox))
                    connect(owner, script)
                    val client = requireNotNull(owner.client)
                    val (id, agent) = script.sessionInfo
                    assertEquals(PresenceParams(true), script.presences.receive())
                    owner.sessions.view(agent, id).join()
                    assertEquals(PresenceParams(true, id), script.presences.receive())
                    client.setActive(false)
                    assertEquals(PresenceParams(false), script.presences.receive())
                    client.setActive(true)
                    assertEquals(PresenceParams(true, id), script.presences.receive())
                    owner.sessions.view(agent, null).join()
                    assertEquals(PresenceParams(true), script.presences.receive())
                    owner.sessions.view(agent, id).join()
                    assertEquals(PresenceParams(true, id), script.presences.receive())
                    owner.sessions.leaveView()
                    assertEquals(PresenceParams(true), script.presences.receive())
                }
            }
        }

        test("server inbox migrates locally settled sessions once") {
            with(it) {
                val prefs = MemoryPreferences()
                val key = "sessions.settled.test"
                prefs.set(key, """["session","deleted"]""")
                prefs.set("sessions.settled.other", """["other-session"]""")
                withOwner(it.testScope, prefs) { owner, _, _ ->
                    val script = Script("A", serverFeatures = setOf(ServerFeature.SessionInbox))
                    connect(owner, script)
                    val info = script.sessionInfo
                    assertEquals(UpdateSessionParams(info.agentId, info.id, settled = true), script.inboxUpdates.receive())
                    owner.sessions.state.first { info.id in it.settled }
                    withTimeout(5_000) { while (prefs.get(key) != null) yield() }
                    assertEquals("""["other-session"]""", prefs.get("sessions.settled.other"))
                    val otherConnection = Script("B", serverFeatures = setOf(ServerFeature.SessionInbox))
                    connect(owner, otherConnection)
                    owner.sessions.loadSessions(info.agentId).join()
                    assertTrue(otherConnection.inboxUpdates.tryReceive().isFailure)
                }
            }
        }

        test("mutable transcript windows publish atomically and retain message ids") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("A")
                    connect(owner, script)
                    owner.sessions.loadSessions(AgentId("agent")).join()
                    owner.sessions.view(AgentId("agent"), SessionId("session")).join()
                    owner.sessions.state.first { it.sessions[SessionId("session")]?.loaded == true }
                    val observed = mutableListOf<List<SessionEntry>>()
                    val observer = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        owner.sessions.state.collect { state -> observed.add(state.sessions.getValue(SessionId("session")).entries) }
                    }
                    val history = List(2000) { SessionEntry.AssistantMessage("history $it", "m$it") }
                    repeat(20) { token ->
                        val entries = history + SessionEntry.AssistantMessage("token $token", "stream")
                        script.event(SessionOperations.Updates, SessionUpdate(AgentId("agent"), SessionId("session"), SessionChange.Snapshot(SessionSnapshot(0, entries.size, entries, LiveState(running = token < 19)))))
                        owner.sessions.state.first { it.sessions[SessionId("session")]?.entries == entries }
                    }
                    observer.cancelAndJoin()
                    assertTrue(observed.all { it.isNotEmpty() })
                    val final = owner.sessions.state.value.sessions.getValue(SessionId("session"))
                    assertEquals(2001, final.entries.size)
                    assertEquals("stream", (final.entries.last() as SessionEntry.AssistantMessage).messageId)
                    assertFalse(final.live.running)
                    assertTrue(final.loaded)
                }
            }
        }

        test("a parked snapshot keeps the approval without duplicating buffered transcript items") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("A")
                    connect(owner, script)
                    owner.sessions.loadSessions(AgentId("agent")).join()
                    owner.sessions.view(AgentId("agent"), SessionId("session")).join()
                    owner.sessions.state.first { it.sessions[SessionId("session")]?.loaded == true }
                    val session = SessionId("session")
                    val approval = PendingInteraction.Approval(InteractionId("approval"), ToolCallId("call"), "deploy", "{}", null, Risk.High, null, false)
                    val entries = listOf(SessionEntry.AssistantMessage("Deploying", "message"), SessionEntry.ToolCall(approval.toolCallId, "deploy", "{}"))
                    val outcome = RunOutcome.Interrupted(listOf(Interrupt(approval.id.value, "tool_call", toolCallId = approval.toolCallId.value)))
                    val run = listOf(
                        AgUiEvent.RunStarted(session.value, "run"),
                        AgUiEvent.TextMessageStart("message"), AgUiEvent.TextMessageContent("message", "Deploying"), AgUiEvent.TextMessageEnd("message"),
                        AgUiEvent.ToolCallStart("call", "deploy"), AgUiEvent.ToolCallArgs("call", "{}"), AgUiEvent.ToolCallEnd("call"),
                        AgUiEvent.RunFinished(session.value, "run", outcome),
                    ).mapIndexed { index, event -> SessionChange.Run(event, "run", index) }
                    val live = LiveState(running = true, pending = listOf(approval))
                    script.event(SessionOperations.Updates, SessionUpdate(AgentId("agent"), session, SessionChange.Snapshot(SessionSnapshot(0, entries.size, entries, live, run))))
                    val data = owner.sessions.state.first { it.sessions[session]?.run?.outcome == outcome }.sessions.getValue(session)
                    assertFalse(data.run.running)
                    assertTrue(data.run.messages.isEmpty())
                    assertTrue(data.run.tools.isEmpty())
                    assertEquals(listOf("text-message", "tool-call"), data.items.map { it.id })
                    assertEquals(approval, assertIs<ChatItem.ToolCall>(data.items.last()).approval)
                    assertEquals(listOf(approval.id), pendingRequests(data.items, data.live.pending, data.live.staged).map { it.id })
                    assertEquals(live, data.live)
                }
            }
        }

        test("continued frames render each committed item once") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("A")
                    connect(owner, script)
                    owner.sessions.loadSessions(AgentId("agent")).join()
                    owner.sessions.view(AgentId("agent"), SessionId("session")).join()
                    owner.sessions.state.first { it.sessions[SessionId("session")]?.loaded == true }
                    val session = SessionId("session")
                    fun update(change: SessionChange) = SessionUpdate(AgentId("agent"), session, change)
                    val first = SessionEntry.AssistantMessage("first", "m1")
                    val second = SessionEntry.AssistantMessage("second", "m2")
                    val run = listOf(
                        AgUiEvent.RunStarted(session.value, "run"), AgUiEvent.TextMessageStart("m1"), AgUiEvent.TextMessageContent("m1", "first"),
                        AgUiEvent.TextMessageStart("m2"), AgUiEvent.TextMessageContent("m2", "second"), AgUiEvent.TextMessageStart("m3"), AgUiEvent.TextMessageContent("m3", "live"),
                    ).mapIndexed { index, event -> SessionChange.Run(event, "run", index) }
                    script.event(SessionOperations.Updates, update(SessionChange.Snapshot(SessionSnapshot(0, 3, listOf(first), LiveState(running = true), run.take(3)))))
                    script.event(SessionOperations.Updates, update(SessionChange.Continued(1, entries = listOf(second, SessionEntry.UserMessage("third")))))
                    script.event(SessionOperations.Updates, update(SessionChange.Continued(run = run.drop(3))))
                    val data = owner.sessions.state.first { it.sessions[session]?.run?.messages?.any { m -> m.id == "m3" } == true }.sessions.getValue(session)
                    assertEquals(listOf("first", "second", "third"), data.entries.map { (it as? SessionEntry.AssistantMessage)?.text ?: (it as SessionEntry.UserMessage).text })
                    assertEquals(listOf("m3"), data.run.messages.map { it.id })
                }
            }
        }

        test("selected attachments respect legacy and explicit server support") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val legacy = SessionCapabilities(server = ServerCapabilities("test", setOf(ServerFeature.Attachments)), inputs = mapOf(
                        "text" to CapabilityState(), "image" to CapabilityState(), "file" to CapabilityState.unsupported("No native files"),
                    ))
                    for (caps in listOf(legacy, legacy.copy(attachments = mapOf("text/plain" to CapabilityState(), "image/png" to CapabilityState())))) {
                        connect(owner, Script("A", caps))
                        val store = store()
                        val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), null))
                        store.put("session", vm)
                        vm.state.first { it.capabilities == caps }
                        vm.addAttachments(listOf(UploadAttachmentParams("note.txt", "aGk=")))
                        if (caps.attachments == null) {
                            assertTrue(vm.state.value.attachments.isEmpty())
                            assertEquals("No native files", vm.state.value.errors.last())
                        } else {
                            assertEquals(listOf("note.txt"), vm.state.value.attachments.map { it.upload.name })
                            assertTrue(vm.state.value.errors.isEmpty())
                        }
                        val before = vm.state.value.attachments
                        vm.addAttachments(listOf(UploadAttachmentParams("note.pdf", "aGk=")))
                        assertEquals(before, vm.state.value.attachments)
                        assertTrue(vm.state.value.errors.isNotEmpty())
                        vm.addAttachments(listOf(UploadAttachmentParams("photo.png", "aGk=")))
                        assertEquals(before.size + 1, vm.state.value.attachments.size)
                        store.clearAndJoin()
                    }
                }
            }
        }

        test("late board loads and errors cannot replace the new server") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    for (error in listOf(false, true)) {
                        val a = Script("A")
                        connect(owner, a)
                        a.hold(TaskOperations.List.name, error)
                        val old = owner.board.load()
                        a.blocked.receive()
                        val b = Script("B")
                        connect(owner, b)
                        owner.board.load().join()
                        val expected = owner.board.state.value
                        a.release.complete(Unit)
                        old.join()
                        assertEquals(expected, owner.board.state.value)
                        assertEquals("B", expected.tasks?.single()?.title)
                        assertNull(expected.error)
                        assertTrue(old.isCancelled)
                    }
                }
            }
        }

        test("late pagination and history cannot alter shared ids or block new pages") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val a = Script("A")
                    connect(owner, a)
                    owner.sessions.loadSessions(AgentId("agent")).join()
                    owner.sessions.view(AgentId("agent"), SessionId("session")).join()
                    owner.sessions.state.first { it.sessions[SessionId("session")]?.loaded == true }
                    a.hold(SessionOperations.List.name)
                    a.hold(SessionOperations.History.name)
                    val page = owner.sessions.loadSessions(AgentId("agent"), more = true)
                    val history = owner.sessions.loadOlder(SessionId("session"))
                    repeat(2) { a.blocked.receive() }
                    val b = Script("B")
                    connect(owner, b)
                    owner.sessions.loadSessions(AgentId("agent")).join()
                    owner.sessions.view(AgentId("agent"), SessionId("session")).join()
                    owner.sessions.state.first { it.sessions[SessionId("session")]?.loaded == true }
                    val expected = owner.sessions.state.value
                    a.release.complete(Unit)
                    page.join(); history.join()
                    assertEquals(expected, owner.sessions.state.value)
                    assertFalse(owner.sessions.state.value.sessions.getValue(SessionId("session")).loadingOlder)
                    owner.sessions.loadSessions(AgentId("agent"), more = true).join()
                    assertEquals(2, b.calls.count { it == SessionOperations.List.name })
                    assertEquals("B", owner.sessions.state.value.lists.getValue(AgentId("agent")).sessions.single().title)
                }
            }
        }

        test("pending create and update cannot publish or turn cancellation into ui errors") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    for (method in listOf(TaskOperations.Create.name, TaskOperations.Update.name)) {
                        for (error in listOf(false, true)) {
                            val a = Script("A")
                            connect(owner, a)
                            owner.board.load().join()
                            val store = store()
                            val vm = BoardViewModel(owner.board)
                            store.put("board", vm)
                            vm.adding(true)
                            a.hold(method, error)
                            if (method == TaskOperations.Create.name) vm.add(CreateTaskParams("new"))
                            else vm.update(UpdateTaskParams("task", title = "edited"))
                            a.blocked.receive()
                            val b = Script("B")
                            connect(owner, b)
                            owner.board.load().join()
                            val expected = owner.board.state.value
                            a.release.complete(Unit)
                            a.finished.await()
                            yield()
                            assertEquals(expected, owner.board.state.value)
                            assertEquals(emptyList(), vm.state.value.errors)
                            assertTrue(vm.state.value.adding)
                            store.clearAndJoin()
                        }
                    }
                }
            }
        }

        test("pending session creation cannot send to either server after switching") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val a = Script("A")
                    connect(owner, a)
                    a.hold(SessionOperations.Create.name)
                    val send = CoroutineScope(currentCoroutineContext()).async {
                        owner.run {
                            val id = owner.sessions.createSession(AgentId("agent")).id
                            owner.sessions.send(AgentId("agent"), id, "hello")
                        }
                    }
                    a.blocked.receive()
                    val b = Script("B")
                    connect(owner, b)
                    a.release.complete(Unit)
                    send.join()
                    assertTrue(send.isCancelled)
                    assertFalse(ChatOperations.Send.name in a.calls)
                    assertFalse(ChatOperations.Send.name in b.calls)
                }
            }
        }

        test("initial config refresh does not duplicate a load started after activation") {
            with(it.testScope) {
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val access = DeviceAccess(MemoryPreferences(), object : DeviceReader {
                    override val kinds = emptyList<String>()
                    override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                    override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                })
                val owner = ConnectedServer(Notifications(emptyList()), access)
                val script = Script("Initial")
                val client = KinuvoClient("local:test", "test", transport = DirectTransport(script, "", backgroundScoped = true, dispatcher = StandardTestDispatcher(testScheduler)),
                    dispatcher = StandardTestDispatcher(testScheduler))
                try {
                    owner.open(client, "local:test")
                    client.connect()
                    owner.activate()
                    owner.config.load(AgentId("agent")).join()
                    owner.config.providers.first { it != null }
                    runCurrent()
                    assertEquals(1, script.calls.count { it == SkillOperations.List.name })
                } finally {
                    val work = owner.scope.coroutineContext.job
                    owner.close(); client.dispose(); work.join()
                    Dispatchers.resetMain()
                }
            }
        }

        test("pending config mutations cannot edit or request followups on the new server") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    for (method in listOf(AgentOperations.Update.name, SkillOperations.Save.name)) {
                        val a = Script("A")
                        connect(owner, a)
                        a.hold(method)
                        val mutation = CoroutineScope(currentCoroutineContext()).async {
                            if (method == AgentOperations.Update.name) owner.config.updateAgent(UpdateAgentParams(AgentId("agent"), name = "changed"))
                            else owner.config.saveSkill(SaveSkillParams(AgentId("agent"), "skill", "body", ConfigScope.Agent))
                        }
                        a.blocked.receive()
                        val b = Script("B")
                        connect(owner, b)
                        owner.config.load(AgentId("agent")).join()
                        val expected = owner.config.state.value
                        val skills = b.calls.count { it == SkillOperations.List.name }
                        a.release.complete(Unit)
                        mutation.join()
                        assertTrue(mutation.isCancelled)
                        assertEquals(expected, owner.config.state.value)
                        assertEquals(skills, b.calls.count { it == SkillOperations.List.name })
                    }
                }
            }
        }

        test("late open and connect failures cannot replace the new ready server") {
            with(it) {
                withOwner(it.testScope) { owner, _, access ->
                    for (preparing in listOf(false, true)) {
                        val a = Script("A")
                        val b = Script("B")
                        val entered = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        var first = true
                        val embedded = object : EmbeddedServer {
                            override suspend fun endpoint(): Endpoint {
                                if (!first) return Endpoint("local:test", "token", transport = { DirectTransport(b, "", backgroundScoped = true, dispatcher = dispatcher) })
                                first = false
                                if (preparing) withContext(NonCancellable) { entered.complete(Unit); release.await() }
                                return Endpoint("local:test", "token", transport = { DirectTransport(a, "", backgroundScoped = true, dispatcher = dispatcher) })
                            }
                        }
                        val prefs = MemoryPreferences()
                        val servers = Servers(prefs, embedded, prefs.credentials)
                        val store = store()
                        val app = AppViewModel(servers, Device("test"), owner, access, dispatcher = dispatcher)
                        store.put("app", app)
                        if (!preparing) a.hold(ConnectionOperations.Connect.name, error = true)
                        app.use(Server.Embedded)
                        if (preparing) entered.await() else a.blocked.receive()
                        app.use(Server.Embedded)
                        app.state.first { (it.connection as? Connection.Ready)?.client?.lastConnect?.serverName == "B" }
                        val ready = app.state.value.connection
                        if (preparing) release.complete(Unit) else { a.release.complete(Unit); a.finished.await() }
                        yield()
                        assertEquals(ready, app.state.value.connection)
                        assertSame((ready as Connection.Ready).client, owner.client)
                        assertNull(app.state.value.notice)
                        store.clearAndJoin()
                    }
                }
            }
        }

        test("direct session rpc cannot publish after the screen server ends") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val a = Script("A")
                    connect(owner, a)
                    a.hold(ProviderOperations.Models.name, error = true)
                    val store = store()
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), null))
                    store.put("session", vm)
                    a.blocked.receive()
                    connect(owner, Script("B"))
                    val expected = vm.state.value
                    a.release.complete(Unit)
                    a.finished.await()
                    yield()
                    assertEquals(expected, vm.state.value)
                    assertEquals(emptyList(), vm.state.value.errors)
                    store.clearAndJoin()
                }
            }
        }

        test("reconnect catches up cached sessions without resetting them") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val first = Script("A")
                    val second = Script("A")
                    val sockets = Channel<Script>(Channel.UNLIMITED)
                    sockets.send(first); sockets.send(second)
                    val client = KinuvoClient("local:test", "test", dispatcher = dispatcher, transport = scriptTransport(dispatcher) { sockets.receive() })
                    owner.open(client, "local:test")
                    serverJobs += owner.scope.coroutineContext.job
                    client.connect()
                    owner.activate()
                    owner.sessions.loadSessions(AgentId("agent")).join()
                    owner.sessions.view(AgentId("agent"), SessionId("session")).join()
                    owner.sessions.state.first { it.sessions[SessionId("session")]?.loaded == true }
                    val data = owner.sessions.state.value.sessions.getValue(SessionId("session"))
                    first.disconnect()
                    second.caughtUp.await()
                    assertEquals(data.seen, second.after)
                    assertEquals(data.entries, owner.sessions.state.value.sessions.getValue(SessionId("session")).entries)
                    owner.sessions.state.first { it.lists[AgentId("agent")]?.sessions?.single()?.title == "A" }
                }
            }
        }

        test("settings reconnect does not retain disconnect errors or clear validation errors") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val first = Script("A")
                    val second = Script("A")
                    val third = Script("A")
                    val sockets = Channel<Script>(Channel.UNLIMITED)
                    sockets.send(first); sockets.send(second); sockets.send(third)
                    val client = KinuvoClient("local:test", "test", dispatcher = dispatcher, transport = scriptTransport(dispatcher) { sockets.receive() })
                    owner.open(client, "local:test")
                    serverJobs += owner.scope.coroutineContext.job
                    client.connect()
                    owner.activate()
                    val vm = SettingsViewModel(owner.routines, owner.config, AppSchemeBrowser {}, Route.Settings(AgentId("agent")))
                    store().put("settings", vm)
                    vm.loadModels().join()
                    first.ignore(AgentOperations.SaveServerRules.name)
                    val saving = vm.saveServerRules(TrustRules())
                    first.blocked.receive()
                    first.disconnect()
                    saving.join()
                    assertTrue(vm.state.value.errors.isEmpty())
                    second.modelsLoaded.receive()
                    vm.loadModels().join()
                    assertTrue(vm.state.value.errors.isEmpty())

                    vm.saveServerRules(TrustRules()).join()
                    val errors = vm.state.value.errors
                    assertEquals(listOf("Unsupported in test: ${AgentOperations.SaveServerRules.name}"), errors)
                    second.disconnect()
                    third.modelsLoaded.receive()
                    vm.loadModels().join()
                    assertEquals(errors, vm.state.value.errors)
                }
            }
        }

        test("close cancels pending work collectors and notifications and clears caches") {
            with(it) {
                withOwner(it.testScope) { owner, notices, _ ->
                    val a = Script("A")
                    connect(owner, a)
                    owner.board.load().join()
                    a.hold(TaskOperations.List.name, error = true)
                    val load = owner.board.load()
                    a.blocked.receive()
                    owner.close()
                    a.release.complete(Unit)
                    load.join()
                    a.event(TaskOperations.TaskChanged, TaskInfo("task", "list", "List", "late", status = TaskStatus.Waiting))
                    a.event(SessionOperations.SessionChanged, SessionInfo(SessionId("session"), AgentId("agent"), "late", SessionStatus.Waiting))
                    yield()
                    assertEquals(BoardData(), owner.board.state.value)
                    assertEquals(RepositoryState(), owner.sessions.state.value)
                    assertEquals(emptyMap(), owner.config.state.value)
                    assertEquals(DevicesState(), owner.devices.state.value)
                    assertNull(owner.knowledge.changes.value)
                    assertEquals(emptyList(), notices)
                    assertTrue(a.closed.await())
                }
            }
        }

        test("native board uses the same repository and disposes and recreates its state observer") {
            with(it) {
                withOwner(it.testScope) { owner, _, _ ->
                    val script = Script("native")
                    connect(owner, script)
                    val mainThread = Thread.currentThread()
                    val destination = BoardDestination(owner.board)
                    val states = mutableListOf<BoardState>()
                    destination.observe { assertSame(mainThread, Thread.currentThread()); states += it }
                    destination.viewModel.state.first { it.board.tasks != null }
                    destination.viewModel.adding(true)
                    destination.viewModel.add(CreateTaskParams("new"))
                    destination.viewModel.state.first { !it.adding && it.board.tasks?.any { task -> task.id == "new" } == true }
                    destination.viewModel.showDone(true)
                    assertTrue(destination.state.showDone)
                    val destinationJob = destination.viewModel.viewModelScope.coroutineContext.job
                    destination.close()
                    destinationJob.join()
                    val count = states.size
                    script.event(TaskOperations.TaskChanged, TaskInfo("task", "list", "List", "changed", status = TaskStatus.Waiting))
                    owner.board.state.first { it.tasks?.firstOrNull { task -> task.id == "task" }?.status == TaskStatus.Waiting }
                    assertEquals(count, states.size)
                    val cached = owner.board.state.value
                    script.hold(TaskOperations.List.name)
                    val recreated = BoardDestination(owner.board)
                    script.blocked.receive()
                    recreated.viewModel.state.first { it.board == cached }
                    assertFalse(recreated.state.showDone)
                    assertEquals(owner.board.state.value, recreated.state.board)
                    script.release.complete(Unit)
                    script.finished.await()
                    val refreshed = BoardData(listOf(TaskListInfo("list", "List")), listOf(TaskInfo("task", "list", "List", "native")))
                    owner.board.state.first { it == refreshed }
                    recreated.viewModel.state.first { it.board == refreshed }
                    assertEquals(owner.board.state.value, recreated.state.board)
                    val task = TaskInfo("task", "list", "List", "after refresh", status = TaskStatus.Waiting)
                    val updated = refreshed.copy(tasks = listOf(task))
                    script.event(TaskOperations.TaskChanged, task)
                    owner.board.state.first { it == updated }
                    recreated.viewModel.state.first { it.board == updated }
                    assertEquals(owner.board.state.value, recreated.state.board)
                    assertEquals(count, states.size)
                    val recreatedJob = recreated.viewModel.viewModelScope.coroutineContext.job
                    recreated.close()
                    recreatedJob.join()
                }
            }
        }

        test("older agent resolution cannot override quick chat selection or back") {
            with(it) {
                withOwner(it.testScope) { owner, _, access ->
                    val script = Script("selection")
                    connect(owner, script)
                    val prefs = MemoryPreferences()
                    val store = store()
                    val app = AppViewModel(Servers(prefs, credentials = prefs.credentials), Device("test"), owner, access)
                    store.put("app", app)
                    try {
                        for (id in listOf("A", "B", "C")) owner.sessions.loadSessions(AgentId(id)).join()
                        yield()
                        val a = Route.Chat(AgentId("A"), compose = true)
                        app.showView(a)
                        var current: Route = a
                        val open: (Route.Chat) -> Unit = { current = it; app.showView(it) }
                        script.hold(SessionOperations.List.name)
                        app.selectAgent(AgentId("B"), current, compact = false, open)
                        script.blocked.receive()
                        assertNull(app.resolveView(a, a.copy(sessionId = SessionId("old"))))
                        assertNull(app.resolveView(Route.Chat(), a))
                        app.selectAgent(AgentId("C"), current, compact = true, open)
                        val c = current
                        script.release.complete(Unit)
                        script.finished.await()
                        yield()
                        assertEquals(c, current)
                        assertEquals("C", app.state.value.agentId?.value)
                        app.showView(a)
                        assertEquals("A", app.state.value.agentId?.value)
                        assertEquals(a, app.lastView(AgentId("A")))
                    } finally { store.clearAndJoin() }
                }
            }
        }

        test("quick send keeps its agent when selection changes during creation") {
            with(it) {
                withOwner(it.testScope) { owner, _, access ->
                    val script = Script("send")
                    connect(owner, script)
                    val prefs = MemoryPreferences()
                    val store = store()
                    val app = AppViewModel(Servers(prefs, credentials = prefs.credentials), Device("test"), owner, access)
                    store.put("app", app)
                    try {
                        val a = Route.Chat(AgentId("A"))
                        app.showView(a)
                        script.hold(SessionOperations.Create.name)
                        val sending = CoroutineScope(currentCoroutineContext()).async { app.quickSend(AgentId("A"), "hello") }
                        script.blocked.receive()
                        app.selectAgent(AgentId("B"), a, compact = true) { app.showView(it) }
                        script.release.complete(Unit)
                        assertEquals(SessionId("new"), sending.await())
                        val sent = script.requests.single { it.method == ChatOperations.Send.name }
                        val params = ProtocolJson.decodeFromJsonElement(ChatOperations.Send.params, sent.params)
                        assertEquals("A", params.agentId.value)
                        assertEquals("new", params.sessionId?.value)
                        assertEquals("B", app.state.value.agentId?.value)
                    } finally { store.clearAndJoin() }
                }
            }
        }
    }
}
