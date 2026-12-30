@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package kinuvo.app

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kinuvo.app.connection.*
import kinuvo.app.device.DeviceAccess
import kinuvo.app.device.DeviceReader
import kinuvo.app.session.*
import kinuvo.app.navigation.Route
import androidx.lifecycle.ViewModelStore
import kinuvo.client.DisconnectedException
import kinuvo.client.HttpTransport
import kinuvo.client.KinuvoClient
import kinuvo.testing.server.TestServer
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.first
import kinuvo.protocol.*
import kinuvo.protocol.agent.AgentDetails
import kinuvo.protocol.agent.AgentSettings
import kinuvo.protocol.skill.SkillOperations
import kinuvo.protocol.mcp.McpOperations
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.capability.ServerFeature
import kinuvo.protocol.connection.*
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

private class SessionRecoveryFixture(val scope: TestScope, backgroundScoped: Boolean = false, private val browserPairing: Boolean = false) {
    val agent = AgentId("agent")
    val session = SessionId("session")
    val dispatcher = StandardTestDispatcher(scope.testScheduler)
    val bodies = Channel<Pair<ByteChannel, List<ViewRequest>>>(Channel.UNLIMITED)
    val subscriptions = mutableListOf<SubscribeParams>()
    val ranges = mutableListOf<HistoryRangeParams>()
    val history = mutableListOf<SessionEntry>()
    val pairings = mutableListOf<BrowserSessionParams>()
    var rewrite: Long? = null
    var rangeGate: CompletableDeferred<Unit>? = null
    var bootstrapGate: CompletableDeferred<Unit>? = null
    var getGate: CompletableDeferred<Unit>? = null
    var gets = 0
    var configGate: CompletableDeferred<Unit>? = null
    var configGets = 0
    var skillGets = 0
    var failAgents = false
    val listRequests = mutableListOf<SessionsParams>()
    var listGate: CompletableDeferred<Unit>? = null
    var listing: ((SessionsParams) -> SessionPage)? = null
    var listPage = SessionPage(emptyList(), false)
    var rangeSize = 2
    var views = false
    var body: ByteChannel? = null
    var stream = 0
    var sequence = 0
    val description get() = ConnectionDescription(
        serverName = "Test", events = emptyList(), granted = setOf(Capability.Device), operations = if (views) listOf(SessionOperations.Sessions.descriptor) else emptyList(),
        capabilities = ServerCapabilities("server", setOf(ServerFeature.SessionInbox)),
    )
    val http = HttpClient(MockEngine) {
        engine {
            dispatcher = this@SessionRecoveryFixture.dispatcher
            addHandler { request ->
                val name = request.url.encodedPath.substringAfterLast('/')
                if (name == "events") {
                    val body = ByteChannel(autoFlush = true)
                    val registered = request.url.parameters["views"]?.let { ProtocolJson.decodeFromString(ListSerializer(ViewRequest.serializer()), it) }.orEmpty()
                    assertTrue(registered.size <= StreamEvents.MaxViews)
                    bodies.send(body to registered)
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                } else if (name == "session") {
                    pairings += ProtocolJson.decodeFromString(BrowserSessionParams.serializer(), request.body.toByteArray().decodeToString())
                    respond("", HttpStatusCode.NoContent)
                } else if (name == "catalog") {
                    respond(ProtocolJson.encodeToString(ConnectionDescription.serializer(), description))
                } else if (name == "device") {
                    bootstrapGate?.await()
                    respond(ProtocolJson.encodeToString(BootstrapResult.serializer(), BootstrapResult("token", description)))
                } else if (name == AgentOperations.Get.name) {
                    configGets++
                    configGate?.await()
                    val details = AgentDetails(AgentInfo(agent, "Agent", "model"), AgentSettings("model", "medium", "default", "none"), "", "")
                    respond(ProtocolJson.encodeToString(AgentOperations.Get.result, details))
                } else if (name == SkillOperations.List.name) {
                    skillGets++
                    respond("[]")
                } else if (name == McpOperations.List.name) {
                    respond("[]")
                } else if (name == AgentOperations.List.name) {
                    if (failAgents) throw DisconnectedException()
                    respond(ProtocolJson.encodeToString(AgentOperations.List.result, listOf(AgentInfo(agent, "Agent", "model"))))
                } else if (name == SessionOperations.List.name) {
                    val params = ProtocolJson.decodeFromString(SessionsParams.serializer(), request.body.toByteArray().decodeToString())
                    listRequests += params
                    val page = listing?.invoke(params) ?: listPage
                    listGate?.await()
                    respond(ProtocolJson.encodeToString(SessionPage.serializer(), page))
                } else if (name == SessionOperations.Subscribe.name) {
                    subscriptions += ProtocolJson.decodeFromString(SessionOperations.Subscribe.params, request.body.toByteArray().decodeToString())
                    respond("{}")
                } else if (name == SessionOperations.HistoryRange.name) {
                    val params = ProtocolJson.decodeFromString(HistoryRangeParams.serializer(), request.body.toByteArray().decodeToString())
                    ranges += params
                    rangeGate?.await()
                    if (params.rewrite != rewrite) respond(ProtocolJson.encodeToString(WireError.serializer(), WireError(WireErrorCode.Conflict, "Rewritten")), HttpStatusCode.Conflict)
                    else {
                        val next = minOf(params.after + rangeSize, params.cutoff)
                        val entries = (params.after until next).map { SessionChange.Entry(it, history[it]) }
                        respond(ProtocolJson.encodeToString(HistoryRangePage.serializer(), HistoryRangePage(entries, next, rewrite)))
                    }
                } else if (name == SessionOperations.Get.name) {
                    gets++
                    getGate?.await()
                    respond(ProtocolJson.encodeToString(SessionInfo.serializer(), SessionInfo(session, agent, "Chat")))
                } else respond("{}")
            }
        }
    }
    val transport = HttpTransport("https://test", if (browserPairing) "" else "token", http, idleTimeout = 3600.seconds, reconnectDelay = { 0.seconds }, backgroundScoped = backgroundScoped, browserSession = browserPairing)
    val client = KinuvoClient("https://test", "Test", pairingCode = "123456".takeIf { browserPairing }, transport = transport, dispatcher = dispatcher)
    val access = DeviceAccess(MemoryPreferences(), object : DeviceReader {
        override val kinds = emptyList<String>()
        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
        override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
    })
    val owner = ConnectedServer(Notifications(emptyList()), access)
    val repository get() = owner.sessions

    suspend fun start() {
        owner.open(client, "https://test")
        val connecting = scope.async { client.connect() }
        open()
        connecting.await()
        if (browserPairing) owner.activate(client) else repository.attach(client)
        scope.runCurrent()
    }

    suspend fun open(resumed: Boolean = false): List<ViewRequest> {
        scope.runCurrent()
        val (next, requests) = bodies.receive()
        body = next
        if (!resumed) { stream++; sequence = 0 }
        val opened = StreamOpened("stream-$stream", "epoch", resumed)
        next.writeStringUtf8("event: kinuvo:stream\ndata: ${ProtocolJson.encodeToString(StreamOpened.serializer(), opened)}\n\n")
        scope.runCurrent()
        return requests
    }

    suspend fun reset(resumed: Boolean = false): List<ViewRequest> {
        body!!.close()
        return open(resumed)
    }

    suspend fun change(change: SessionChange, agentId: AgentId = agent) {
        val update = ProtocolJson.encodeToJsonElement(SessionOperations.Updates.payload, SessionUpdate(agentId, session, change))
        val payload = "{\"name\":\"${SessionOperations.Updates.name}\",\"payload\":$update}"
        body!!.writeStringUtf8("event: kinuvo:event\nid: stream-$stream:${++sequence}\ndata: $payload\n\n")
        scope.runCurrent()
    }

    suspend fun changed(info: SessionInfo) {
        val update = ProtocolJson.encodeToJsonElement(SessionOperations.SessionChanged.payload, info)
        body!!.writeStringUtf8("event: kinuvo:event\nid: stream-$stream:${++sequence}\ndata: {\"name\":\"${SessionOperations.SessionChanged.name}\",\"payload\":$update}\n\n")
        scope.runCurrent()
    }

    suspend fun page(request: ViewRequest, page: SessionPage, base: Long? = null, revision: Long = 1, payload: JsonElement? = null) {
        val event = ViewEvent(request.id, "view-epoch", revision, base,
            payload ?: ProtocolJson.encodeToJsonElement(SessionPage.serializer(), page))
        body!!.writeStringUtf8("event: kinuvo:${if (base == null) "snapshot" else "delta"}\nid: stream-$stream:${++sequence}\ndata: ${ProtocolJson.encodeToString(ViewEvent.serializer(), event)}\n\n")
        scope.runCurrent()
    }

    fun seed(count: Int) { repeat(count) { history += SessionEntry.UserMessage("$it") } }
    fun data() = repository.state.value.sessions.getValue(session)
    suspend fun watch() { repository.view(agent, session).join(); scope.runCurrent() }
    suspend fun snapshot(first: Int, cutoff: Int = history.size, inline: Int = cutoff - first) =
        change(SessionChange.Snapshot(SessionSnapshot(first, cutoff, history.drop(first).take(inline), rewrite = rewrite)))
    suspend fun close() {
        val work = owner.scope.coroutineContext.job
        owner.close(); client.dispose(); work.join(); http.close()
    }
}

private suspend fun recovery(scope: TestScope, browserPairing: Boolean = false, block: suspend SessionRecoveryFixture.() -> Unit) {
    Dispatchers.setMain(StandardTestDispatcher(scope.testScheduler))
    val fixture = SessionRecoveryFixture(scope, browserPairing = browserPairing)
    try { fixture.block() } finally { fixture.close(); Dispatchers.resetMain() }
}

val SessionRecoveryTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("opening an existing Session after browser pairing and resume loads history and live replies") {
        recovery(testScope, browserPairing = true) {
            start()
            assertEquals("123456", pairings.single().pairingCode)
            assertNull(pairings.single().token)
            seed(2)
            reset(resumed = true)
            val store = ViewModelStore()
            val vm = SessionViewModel(repository, Route.Chat(agent, session))
            store.put("session", vm)
            try {
                testScope.runCurrent()
                assertFalse(vm.state.value.resolving)
                assertEquals(1, gets)
                vm.shown()
                testScope.runCurrent()
                assertEquals(1, subscriptions.size)
                snapshot(0)
                assertTrue(vm.state.value.loaded)
                assertEquals(history, vm.state.value.data?.entries)
                change(SessionChange.Run(AgUiEvent.RunStarted(session.value, "run"), "run", 0))
                change(SessionChange.Run(AgUiEvent.TextMessageContent("reply", "Live reply"), "run", 1))
                assertTrue(vm.state.value.running)
                assertEquals("Live reply", vm.state.value.items.filterIsInstance<ChatItem.Assistant>().single().text)
                change(SessionChange.Entry(2, SessionEntry.AssistantMessage("Live reply", "reply"), "run"))
                change(SessionChange.Run(AgUiEvent.RunFinished(session.value, "run"), "run", 2))
                assertFalse(vm.state.value.running)
                assertEquals("Live reply", vm.state.value.items.filterIsInstance<ChatItem.Assistant>().single().text)
                val reads = gets
                reset(resumed = true)
                assertEquals(reads, gets)
                assertEquals(1, subscriptions.size)
            } finally { store.clearAndJoin() }
        }
    }

    test("resume retains subscriptions and reset uses only applied entries of a partial continuation") {
        recovery(testScope) {
            start(); watch(); seed(8)
            snapshot(0, inline = 2)
            assertEquals(2, data().seen)
            reset(resumed = true)
            assertEquals(1, subscriptions.size)
            change(SessionChange.Continued(2, history.subList(2, 4)))
            reset()
            assertEquals(4, subscriptions.last().after)
            snapshot(4, inline = 1)
            change(SessionChange.Continued(5, history.drop(5)))
            snapshot(4, inline = 1)
            assertEquals(history, data().entries)
            change(SessionChange.Continued(5, history.drop(5)))
            assertEquals(history, data().entries)
            assertEquals(2, subscriptions.size)
        }
    }

    test("a gap beyond the window recovers to a fixed cutoff before draining live commits") {
        recovery(testScope) {
            start(); watch(); seed(3); snapshot(0)
            seed(9)
            rangeGate = CompletableDeferred()
            reset(); snapshot(9, inline = 1)
            assertEquals(3, data().seen)
            assertEquals(12, ranges.single().cutoff)
            change(SessionChange.Continued(10, history.drop(10)))
            history += SessionEntry.UserMessage("live")
            change(SessionChange.Entry(12, history.last()))
            rangeGate!!.complete(Unit); testScope.runCurrent()
            assertEquals(history, data().entries)
            assertEquals(listOf(3, 5, 7, 9, 11), ranges.map { it.after })
            assertTrue(ranges.all { it.cutoff == 12 && it.rewrite == null })
        }
    }

    test("repeated resets cancel partial recovery while new commits keep arriving") {
        recovery(testScope) {
            start(); watch(); seed(2); snapshot(0)
            repeat(3) {
                seed(5)
                rangeGate = CompletableDeferred()
                reset(); snapshot(history.size - 2)
                assertEquals(2, data().seen)
            }
            rangeGate!!.complete(Unit); testScope.runCurrent()
            assertEquals(history, data().entries)
            assertTrue(subscriptions.drop(1).all { it.after == 2 })
        }
    }

    test("rewriting history during range recovery discards partial results and resubscribes") {
        recovery(testScope) {
            start(); watch(); seed(2); snapshot(0)
            seed(6); reset()
            rangeGate = CompletableDeferred()
            snapshot(6)
            rewrite = 42
            history[0] = SessionEntry.UserMessage("rewritten")
            rangeGate!!.complete(Unit); testScope.runCurrent()
            assertEquals(2, data().seen)
            assertEquals(3, subscriptions.size)
            snapshot(0)
            assertEquals(history, data().entries)
            assertEquals(42L, data().rewrite)
        }
    }

    test("offline cache retains only applied history and reconnect recovers an older gap") {
        recovery(testScope) {
            seed(3)
            owner.open(client, "https://test")
            repository.restore(emptyMap(), mapOf(session to CachedSession(agent, 0, history.toList())), null)
            val connecting = testScope.async { client.connect() }; open(); connecting.await()
            repository.attach(client); testScope.runCurrent()
            assertEquals(3, subscriptions.single().after)
            seed(7); snapshot(8)
            assertEquals(history, data().entries)
            assertEquals(history, repository.saved().getValue(session).entries)
            close()
            assertTrue(repository.state.value.sessions.isEmpty())
            assertNull(client.lastConnect)
            assertNull(transport.opening.value)
        }
    }

    test("Agent changes ignore foreign updates and each Agent owns its page view") {
        recovery(testScope) {
            views = true; start(); watch(); seed(1); snapshot(0)
            change(SessionChange.Entry(1, SessionEntry.UserMessage("foreign")), AgentId("other"))
            assertEquals(1, data().seen)
            repository.loadSessions(agent).join()
            val first = open().single()
            val info = SessionInfo(session, agent, "Chat")
            val initial = SessionPage(listOf(info), true, settledCount = 0)
            page(first, initial)
            val favorite = info.copy(favorite = true, settled = true)
            val next = SessionPage(emptyList(), false, favorites = listOf(favorite), settledCount = 7)
            page(first, next, 1, 2, ProtocolJson.encodeToJsonElement(ListSerializer(SessionPageChange.serializer()), initial.diff(next)!!))
            assertEquals(listOf(favorite), repository.state.value.lists.getValue(agent).sessions)
            assertEquals(7, repository.state.value.lists.getValue(agent).settledCount)
            repository.loadSessions(AgentId("other")).join()
            assertEquals(2, open().size)
        }
    }

    test("older pages use bounded queries and live deltas retain loaded pages") {
        recovery(testScope) {
            views = true; start()
            repository.loadSessions(agent).join()
            val first = open().single()
            val info = SessionInfo(session, agent, "Chat", createdAt = 3)
            val initial = SessionPage(listOf(info), true)
            page(first, initial)
            val older = info.copy(id = SessionId("older"), title = "Older", createdAt = 2)
            listPage = SessionPage(listOf(older), true)
            repository.loadSessions(agent, more = true).join()
            assertEquals(session, listRequests.single().before)
            assertEquals(30, listRequests.single().limit)
            val favorite = info.copy(favorite = true)
            val next = SessionPage(listOf(favorite), true, favorites = listOf(favorite), settledCount = 7)
            page(first, next, 1, 2, ProtocolJson.encodeToJsonElement(ListSerializer(SessionPageChange.serializer()), initial.diff(next)!!))
            val list = repository.state.value.lists.getValue(agent)
            assertEquals(listOf(favorite, older), list.sessions)
            assertEquals(older.id, list.nextBefore)
            assertEquals(7, list.settledCount)
            assertEquals(first.id, reset(resumed = true).single().id)
        }
    }

    test("more than 32 Agents connect and selection replaces the least recently used view") {
        recovery(testScope) {
            views = true; start()
            val agents = (0 until 40).map { AgentId("agent-$it") }
            repository.retainAgents(agents.toSet())
            val registered = mutableListOf<ViewRequest>()
            for (agent in agents.take(StreamEvents.MaxViews)) {
                repository.loadSessions(agent).join()
                registered.clear()
                registered += open()
            }
            for (agent in agents.drop(StreamEvents.MaxViews)) repository.loadSessions(agent).join()
            assertEquals(8, listRequests.size)
            assertEquals(StreamEvents.MaxViews, reset(resumed = true).size)
            repository.showAgent(agents.last())
            val selected = open()
            fun List<ViewRequest>.agents() = map { ProtocolJson.decodeFromJsonElement(SessionListParams.serializer(), it.params).agentId }
            assertEquals(StreamEvents.MaxViews, selected.size)
            assertTrue(agents.last() in selected.agents())
            assertFalse(agents[StreamEvents.MaxViews - 1] in selected.agents())
            repository.showAgent(agents[0])
            testScope.runCurrent()
            repository.showAgent(agents[StreamEvents.MaxViews - 1])
            val switched = open()
            assertTrue(agents[0] in switched.agents())
            assertTrue(agents[StreamEvents.MaxViews - 1] in switched.agents())
            repository.retainAgents(setOf(agents[0]))
            assertEquals(listOf(agents[0]), open().agents())
            assertTrue(repository.state.value.lists.keys.all { it == agents[0] })
        }
    }

    test("reset retries a superseded query when all live Agent views are occupied") {
        recovery(testScope) {
            views = true; start()
            repeat(StreamEvents.MaxViews) {
                repository.loadSessions(AgentId("live-$it")).join()
                open()
            }
            val info = SessionInfo(session, agent, "Before")
            listPage = SessionPage(listOf(info), false, settledCount = 1)
            repository.loadSessions(agent).join()
            listGate = CompletableDeferred()
            val loading = repository.loadSessions(agent)
            testScope.runCurrent()
            reset()
            listPage = SessionPage(listOf(info.copy(title = "After")), false, settledCount = 9)
            listGate!!.complete(Unit)
            loading.join(); testScope.runCurrent()
            assertEquals(3, listRequests.count { it.agentId == agent })
            val list = repository.state.value.lists.getValue(agent)
            assertEquals("After", list.sessions.single().title)
            assertEquals(9, list.settledCount)
        }
    }

    test("fresh snapshots discard exhausted tails and expose new pages across an offline gap") {
        recovery(testScope) {
            views = true; start()
            repository.loadSessions(agent).join()
            val request = open().single()
            val old = (40 downTo 1).map { SessionInfo(SessionId("s$it"), agent, "Old $it", createdAt = it.toLong()) }
            page(request, SessionPage(old.take(30), true))
            listPage = SessionPage(old.drop(30), false)
            repository.loadSessions(agent, more = true).join()
            assertEquals(40, repository.state.value.lists.getValue(agent).sessions.size)
            assertFalse(repository.state.value.lists.getValue(agent).hasMore)
            val added = (75 downTo 41).map { SessionInfo(SessionId("s$it"), agent, "New $it", createdAt = it.toLong()) }
            val all = added + old.map { it.copy(title = "Updated ${it.id}") }
            val fresh = reset().single()
            page(fresh, SessionPage(all.take(30), true))
            val list = repository.state.value.lists.getValue(agent)
            assertEquals(all.take(30), list.sessions)
            assertTrue(list.hasMore)
            listing = { params ->
                val from = all.indexOfFirst { it.id == params.before } + 1
                SessionPage(all.drop(from).take(30), from + 30 < all.size)
            }
            while (repository.state.value.lists.getValue(agent).hasMore) repository.loadSessions(agent, more = true).join()
            assertEquals(all, repository.state.value.lists.getValue(agent).sessions)
        }
    }

    test("equal replacement snapshots and view re-registration discard paginated tails") {
        recovery(testScope) {
            views = true; start()
            repository.loadSessions(agent).join()
            var request = open().single()
            val newest = SessionInfo(session, agent, "Newest", createdAt = 2)
            val window = SessionPage(listOf(newest), true)
            page(request, window)
            val older = newest.copy(id = SessionId("older"), createdAt = 1)
            listPage = SessionPage(listOf(older), false)
            repository.loadSessions(agent, more = true).join()
            request = reset().single()
            page(request, window)
            assertEquals(listOf(newest), repository.state.value.lists.getValue(agent).sessions)
            assertTrue(repository.state.value.lists.getValue(agent).hasMore)
            repository.loadSessions(agent, more = true).join()
            repeat(StreamEvents.MaxViews - 1) {
                val other = AgentId("live-$it")
                repository.loadSessions(other).join(); open()
                repository.showAgent(other); testScope.runCurrent()
            }
            val originalView = request.id
            repository.showAgent(AgentId("selected"))
            assertTrue(open().none { ProtocolJson.decodeFromJsonElement(SessionListParams.serializer(), it.params).agentId == agent })
            repository.showAgent(agent)
            request = open().single { ProtocolJson.decodeFromJsonElement(SessionListParams.serializer(), it.params).agentId == agent }
            assertNotEquals(originalView, request.id)
            page(request, window)
            assertEquals(listOf(newest), repository.state.value.lists.getValue(agent).sessions)
            assertTrue(repository.state.value.lists.getValue(agent).hasMore)
        }
    }

    test("bounded favorites are fully loaded for query lists and live snapshots") {
        for (live in listOf(false, true)) recovery(testScope) {
            views = live
            val favorites = (100 downTo 1).map { SessionInfo(SessionId("f$it"), agent, "Favorite $it", favorite = true, createdAt = it.toLong()) }
            val recent = SessionInfo(session, agent, "Recent", createdAt = 101)
            val initial = SessionPage(listOf(recent), true, favorites.take(2), favoritesNextBefore = favorites[1].id)
            listing = { params ->
                if (!params.favoritesOnly) initial else {
                    val from = favorites.indexOfFirst { it.id == params.before } + 1
                    SessionPage(favorites.drop(from).take(7), from + 7 < favorites.size)
                }
            }
            start()
            repository.loadSessions(agent).join()
            if (live) page(open().single(), initial)
            assertEquals(listOf(recent) + favorites, repository.state.value.lists.getValue(agent).sessions)
            assertTrue(listRequests.filter { it.favoritesOnly }.all { it.before != null })
        }
    }

    test("favorites continuation retries transient failures and keeps collecting live changes") {
        recovery(testScope) {
            views = true
            val pinned = SessionInfo(SessionId("pinned"), agent, "Pinned", favorite = true)
            val overflow = pinned.copy(id = SessionId("overflow"), title = "Overflow")
            val initial = SessionPage(emptyList(), false, listOf(pinned), favoritesNextBefore = pinned.id)
            var failures = 1
            listing = { if (failures-- > 0) error("Temporary failure") else SessionPage(listOf(overflow), false) }
            start()
            repository.loadSessions(agent).join()
            val request = open().single()
            page(request, initial)
            assertEquals(1, listRequests.size)
            testScope.advanceTimeBy(249); testScope.runCurrent()
            assertEquals(1, listRequests.size)
            testScope.advanceTimeBy(1); testScope.runCurrent()
            assertEquals(setOf(pinned.id, overflow.id), repository.state.value.lists.getValue(agent).sessions.map { it.id }.toSet())
            val next = initial.copy(settledCount = 8)
            page(request, next, 1, 2, ProtocolJson.encodeToJsonElement(ListSerializer(SessionPageChange.serializer()), initial.diff(next)!!))
            assertEquals(8, repository.state.value.lists.getValue(agent).settledCount)
        }
    }

    test("failed favorites hydration is bounded and retries on a resumed opening") {
        recovery(testScope) {
            views = true
            val pinned = SessionInfo(SessionId("pinned"), agent, "Pinned", favorite = true)
            val overflow = pinned.copy(id = SessionId("overflow"))
            val initial = SessionPage(emptyList(), false, listOf(pinned), favoritesNextBefore = pinned.id)
            listing = { error("Offline") }
            start()
            repository.loadSessions(agent).join()
            val request = open().single()
            page(request, initial)
            testScope.advanceTimeBy(750); testScope.runCurrent()
            assertEquals(3, listRequests.size)
            assertEquals(listOf(pinned), repository.state.value.lists.getValue(agent).sessions)
            testScope.advanceTimeBy(60_000); testScope.runCurrent()
            assertEquals(3, listRequests.size)
            val next = initial.copy(settledCount = 8)
            page(request, next, 1, 2, ProtocolJson.encodeToJsonElement(ListSerializer(SessionPageChange.serializer()), initial.diff(next)!!))
            assertEquals(3, listRequests.size)
            assertEquals(8, repository.state.value.lists.getValue(agent).settledCount)
            listing = { SessionPage(listOf(overflow), false) }
            reset(resumed = true)
            assertEquals(4, listRequests.size)
            assertEquals(setOf(pinned.id, overflow.id), repository.state.value.lists.getValue(agent).sessions.map { it.id }.toSet())
        }
    }

    for (rename in listOf(true, false)) test("overflow favorites receive ${if (rename) "renames" else "un-favorites"} without a view delta") {
        recovery(testScope) {
            views = true
            val pinned = SessionInfo(SessionId("pinned"), agent, "Pinned", favorite = true, createdAt = 2)
            var overflow = pinned.copy(id = SessionId("overflow"), title = "Overflow", createdAt = 1)
            val initial = SessionPage(emptyList(), false, listOf(pinned), favoritesNextBefore = pinned.id)
            listing = { SessionPage(listOf(overflow).filter { it.favorite }, false) }
            start()
            repository.loadSessions(agent).join()
            val request = open().single()
            page(request, initial)
            overflow = if (rename) overflow.copy(title = "Renamed") else overflow.copy(favorite = false)
            changed(overflow)
            val expected = if (rename) listOf(pinned, overflow) else listOf(pinned)
            assertEquals(expected, repository.state.value.lists.getValue(agent).sessions)
            val next = initial.copy(settledCount = 3)
            page(request, next, 1, 2, ProtocolJson.encodeToJsonElement(ListSerializer(SessionPageChange.serializer()), initial.diff(next)!!))
            assertEquals(expected, repository.state.value.lists.getValue(agent).sessions)
        }
    }

    test("overflow edits arriving during hydration supersede the query response") {
        recovery(testScope) {
            views = true
            val pinned = SessionInfo(SessionId("pinned"), agent, "Pinned", favorite = true, createdAt = 2)
            val overflow = pinned.copy(id = SessionId("overflow"), title = "Overflow", createdAt = 1)
            val initial = SessionPage(emptyList(), false, listOf(pinned), favoritesNextBefore = pinned.id)
            listing = { SessionPage(listOf(overflow), false) }
            listGate = CompletableDeferred()
            start()
            repository.loadSessions(agent).join()
            page(open().single(), initial)
            val renamed = overflow.copy(title = "Renamed")
            changed(renamed)
            listGate!!.complete(Unit); testScope.runCurrent()
            assertEquals(listOf(pinned, renamed), repository.state.value.lists.getValue(agent).sessions)
        }
    }

    test("config load spanning the first opening is retried without duplicate followups") {
        recovery(testScope) {
            owner.open(client, "https://test")
            owner.config.attach(client)
            val connecting = testScope.async { client.connect() }
            testScope.runCurrent()
            configGate = CompletableDeferred()
            val load = owner.config.load(agent)
            testScope.runCurrent()
            assertTrue(agent in owner.config.state.value)
            assertEquals(0, configGets)
            open()
            connecting.await()
            assertEquals(2, configGets)
            configGate!!.complete(Unit)
            load.join(); testScope.runCurrent()
            val config = owner.config.state.value.getValue(agent)
            assertEquals("Agent", config.details?.info?.name)
            assertEquals(emptyList(), config.skills)
            assertEquals(emptyList(), config.mcp)
            assertEquals(1, skillGets)
        }
    }

    test("reset during connect invalidates the first opening and subscribes the replacement") {
        recovery(testScope) {
            owner.open(client, "https://test")
            repository.restore(emptyMap(), mapOf(session to CachedSession(agent, 0, listOf(SessionEntry.UserMessage("cached")))), null)
            repository.attach(client)
            val connecting = testScope.async { client.connect(retry = true) }
            testScope.runCurrent()
            bodies.receive().first.close()
            open()
            connecting.await(); testScope.runCurrent()
            assertEquals(1, subscriptions.single().after)
        }
    }

    test("foreground and background SDK instances keep independent positions and subscriptions") {
        recovery(testScope) {
            val background = SessionRecoveryFixture(testScope, backgroundScoped = true)
            try {
                start(); watch(); seed(2); snapshot(0)
                background.start(); background.watch(); background.seed(1); background.snapshot(0)
                client.setActive(false); background.client.setActive(false); testScope.runCurrent()
                assertNull(transport.connectedStream.value)
                assertNotNull(background.transport.connectedStream.value)
                assertEquals(1, background.subscriptions.size)
                client.setActive(true); open()
                assertEquals(2, subscriptions.last().after)
                assertEquals(2, subscriptions.size)
                assertEquals(1, background.data().seen)
                assertEquals(1, background.subscriptions.size)
                close()
                background.change(SessionChange.Entry(1, SessionEntry.UserMessage("still here")))
                assertEquals(2, background.data().seen)
            } finally { background.close() }
        }
    }

    test("family models refresh after a reset while resume preserves their reads") {
        recovery(testScope) {
            start()
            var reads = 0
            val collector = testScope.launch { client.refreshes { reads++ } }
            testScope.runCurrent()
            assertEquals(1, reads)
            reset(resumed = true)
            assertEquals(1, reads)
            reset()
            assertEquals(2, reads)
            collector.cancelAndJoin()
        }
    }

    test("a family observer attached after resume loads once and refreshes on reset") {
        recovery(testScope) {
            start(); reset(resumed = true)
            var reads = 0
            val collector = testScope.launch { client.refreshes { reads++ } }
            testScope.runCurrent()
            assertEquals(1, reads)
            reset(resumed = true)
            assertEquals(1, reads)
            reset()
            assertEquals(2, reads)
            collector.cancelAndJoin()
        }
    }

    test("an unresolved Session retries on a resumed stream") {
        recovery(testScope) {
            start()
            failAgents = true
            val store = ViewModelStore()
            val vm = SessionViewModel(repository, Route.Chat())
            store.put("session", vm)
            try {
                testScope.runCurrent()
                assertTrue(vm.state.value.resolving)
                failAgents = false
                reset(resumed = true)
                assertFalse(vm.state.value.resolving)
            } finally { store.clearAndJoin() }
        }
    }

    test("an unresolved Session retries on a replacement stream without a connection state change") {
        recovery(testScope) {
            views = true; start()
            failAgents = true
            val store = ViewModelStore()
            val vm = SessionViewModel(repository, Route.Chat())
            store.put("session", vm)
            try {
                testScope.runCurrent()
                assertTrue(vm.state.value.resolving)
                val connected = client.state.value
                failAgents = false
                repository.loadSessions(agent).join()
                open()
                assertEquals(connected, client.state.value)
                assertFalse(vm.state.value.resolving)
                assertEquals(agent, vm.state.value.route.agentId)
            } finally { store.clearAndJoin() }
        }
    }

    test("resume preserves an unfinished reset refresh while a new reset replaces it") {
        recovery(testScope) {
            start()
            var starts = 0
            var completed = 0
            var gate = CompletableDeferred<Unit>()
            val collector = testScope.launch { client.refreshes { starts++; gate.await(); completed++ } }
            testScope.runCurrent()
            gate.complete(Unit); testScope.runCurrent()
            gate = CompletableDeferred()
            reset()
            assertEquals(2, starts)
            reset(resumed = true)
            gate.complete(Unit); testScope.runCurrent()
            assertEquals(2, completed)
            gate = CompletableDeferred()
            reset()
            reset()
            assertEquals(4, starts)
            gate.complete(Unit); testScope.runCurrent()
            assertEquals(3, completed)
            collector.cancelAndJoin()
        }
    }

    test("run attribution survives caching and foreign commits cannot erase current run text") {
        recovery(testScope) {
            start(); watch(); snapshot(0)
            change(SessionChange.Run(AgUiEvent.RunStarted(session.value, "current"), "current", 0))
            change(SessionChange.Run(AgUiEvent.TextMessageContent("message", "live"), "current", 1))
            change(SessionChange.Entry(0, SessionEntry.AssistantMessage("older", "message"), "previous"))
            assertEquals("live", data().run.messages.single().text)
            assertEquals(listOf("previous"), repository.saved().getValue(session).entryRunIds)
        }
    }

    test("a run whose start follows in Continued keeps snapshot commits out of live items") {
        recovery(testScope) {
            start(); watch()
            change(SessionChange.Snapshot(SessionSnapshot(0, 1, listOf(SessionEntry.AssistantMessage("saved", "message")),
                state = LiveState(running = true), entryRunIds = listOf("run"))))
            change(SessionChange.Continued(run = listOf(
                SessionChange.Run(AgUiEvent.RunStarted(session.value, "run"), "run", 0),
                SessionChange.Run(AgUiEvent.TextMessageContent("message", "saved"), "run", 1),
            )))
            assertTrue(data().run.messages.isEmpty())
            assertEquals(1, data().run.position?.index)
        }
    }

    test("a list requested before discovery becomes a view once connected") {
        recovery(testScope) {
            views = true
            bootstrapGate = CompletableDeferred()
            owner.open(client, "https://test")
            val connecting = testScope.async { client.connect() }
            testScope.runCurrent()
            val loading = repository.loadSessions(agent)
            testScope.runCurrent()
            assertFalse(loading.isCompleted)
            repository.attach(client)
            bootstrapGate!!.complete(Unit)
            open()
            connecting.await(); loading.join()
            val requests = open()
            assertEquals(agent, ProtocolJson.decodeFromJsonElement(SessionListParams.serializer(), requests.single().params).agentId)
        }
    }

    test("read results from a replaced stream cannot reach its connection owner") {
        recovery(testScope) {
            start()
            getGate = CompletableDeferred()
            val reading = testScope.async { runCatching { owner.call { it.call(SessionOperations.Get, SessionParams(agent, session)) } } }
            testScope.runCurrent()
            assertEquals(1, gets)
            reset()
            getGate!!.complete(Unit); testScope.runCurrent()
            assertIs<CancellationException>(reading.await().exceptionOrNull())
        }
    }

    test("real direct views load every older favorite beyond the encoded window", testConfig = TestConfig.testScope(false)) {
        runBlocking {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
                Dispatchers.setMain(main)
                try {
                    withContext(main) {
                        withTimeout(20_000) {
                            val favorites = mutableSetOf<SessionId>()
                            TestServer.start(scenario = {
                                val agent = agent("favorites")
                                repeat(100) { favorites += session(agent, "界".repeat(30_000), favorite = true).id }
                                repeat(30) { session(agent, "界".repeat(30_000)) }
                            }).use { server ->
                                val access = DeviceAccess(MemoryPreferences(), object : DeviceReader {
                                    override val kinds = emptyList<String>()
                                    override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                                    override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                                })
                                val owner = ConnectedServer(Notifications(emptyList()), access)
                                val client = server.client()
                                try {
                                    owner.open(client, "local://test")
                                    client.connect()
                                    owner.sessions.attach(client)
                                    val agent = AgentId("favorites")
                                    owner.sessions.loadSessions(agent).join()
                                    val state = owner.sessions.state.first { it.lists[agent]?.sessions?.count { it.favorite } == 100 }
                                    assertEquals(favorites, state.lists.getValue(agent).sessions.filter { it.favorite }.map { it.id }.toSet())
                                    assertTrue(server.spy.count(SessionOperations.List) > 1)
                                    val window = client.call(SessionOperations.List, SessionsParams(agent))
                                    assertNotNull(window.favoritesNextBefore)
                                    val published = (window.sessions + window.favorites).map { it.id }.toSet()
                                    val overflow = favorites.first { it !in published }
                                    client.call(SessionOperations.Update, UpdateSessionParams(agent, overflow, title = "Renamed"))
                                    owner.sessions.state.first { it.lists[agent]?.sessions?.any { it.id == overflow && it.title == "Renamed" } == true }
                                    client.call(SessionOperations.Update, UpdateSessionParams(agent, overflow, favorite = false))
                                    owner.sessions.state.first { it.lists[agent]?.sessions?.none { it.id == overflow } == true }
                                    assertNull(window.diff(client.call(SessionOperations.List, SessionsParams(agent))))
                                } finally {
                                    val work = owner.scope.coroutineContext.job
                                    owner.close(); client.dispose(); work.join()
                                }
                            }
                        }
                    }
                } finally { Dispatchers.resetMain() }
            }
        }
    }

    test("real direct views stay bounded while queries load more than 200 Sessions", testConfig = TestConfig.testScope(false)) {
        runBlocking {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
                Dispatchers.setMain(main)
                try {
                    withContext(main) {
                        withTimeout(20_000) {
                            TestServer.start(scenario = {
                                val agent = agent("many")
                                repeat(205) { session(agent, "Chat $it") }
                            }).use { server ->
                                val access = DeviceAccess(MemoryPreferences(), object : DeviceReader {
                                    override val kinds = emptyList<String>()
                                    override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                                    override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                                })
                                val owner = ConnectedServer(Notifications(emptyList()), access)
                                val client = server.client()
                                try {
                                    owner.open(client, "local://test")
                                    client.connect()
                                    owner.sessions.attach(client)
                                    val agent = AgentId("many")
                                    owner.sessions.loadSessions(agent).join()
                                    owner.sessions.state.first { it.lists[agent]?.sessions?.size == 30 }
                                    repeat(6) { index ->
                                        owner.sessions.loadSessions(agent, more = true).join()
                                        owner.sessions.state.first { it.lists[agent]?.sessions?.size == minOf(60 + index * 30, 205) }
                                    }
                                    assertFalse(owner.sessions.state.value.lists.getValue(agent).hasMore)
                                    assertEquals(205, owner.sessions.state.value.lists.getValue(agent).sessions.distinctBy { it.id }.size)
                                } finally {
                                    val work = owner.scope.coroutineContext.job
                                    owner.close(); client.dispose(); work.join()
                                }
                            }
                        }
                    }
                } finally { Dispatchers.resetMain() }
            }
        }
    }

}
