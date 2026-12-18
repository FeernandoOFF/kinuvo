@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.device.DeviceOperations
import kinuvo.app.ClientCacheTestFixture.MemoryCache
import kinuvo.protocol.routine.RoutineOperations
import kinuvo.app.ClientCacheTestFixture.FakeServer
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.session.*
import androidx.lifecycle.ViewModelStore
import kinuvo.protocol.*
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.agent.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.*

private class ClientCacheTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val url = "http://home:8787"
    val cached = Snapshot(
        syncedAt = 1_000,
        capabilities = ServerCapabilities("home"),
        agents = listOf(AgentInfo(AgentId("agent"), "Cached", "none")),
        lists = mapOf(AgentId("agent") to SessionList(listOf(SessionInfo(SessionId("session"), AgentId("agent"), "Cached chat")))),
        sessions = mapOf(SessionId("session") to CachedSession(AgentId("agent"), 0, listOf(SessionEntry.UserMessage("hi"), SessionEntry.AssistantMessage("hello", "m1")))),
    )

    suspend fun withApp(transport: suspend (String) -> ScriptRuntime, block: suspend (AppViewModel, MemoryCache) -> Unit) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val store = ViewModelStore()
        val prefs = MemoryPreferences()
        val servers = Servers(prefs, credentials = prefs.credentials, sdkTransport = { url -> scriptTransport { transport(url) } })
        servers.select(servers.remember(Server.Remote(url), "token", "home"))
        servers.onboardingComplete = true
        val cache = MemoryCache().apply { snapshots["home"] = cached }
        val access = DeviceAccess(prefs, object : DeviceReader {
            override val kinds = emptyList<String>()
            override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
            override fun read(requestJson: String, completion: (String) -> Unit) = error("Not used")
        })
        val owner = ConnectedServer(Notifications(emptyList()), access)
        val app = AppViewModel(servers, Device("test"), owner, access, cache)
        store.put("app", app)
        try { block(app, cache) } finally { store.clear(); owner.close(); Dispatchers.resetMain() }
    }

    class MemoryCache : ClientCache {
        val snapshots = mutableMapOf<String, Snapshot>()
        val writes = MutableStateFlow<List<Snapshot>>(emptyList())
        override suspend fun read(server: String) = snapshots[server]
        override suspend fun write(server: String, snapshot: Snapshot) { snapshots[server] = snapshot; writes.value += snapshot }
        override suspend fun remove(server: String) { snapshots -= server }
        var onClear: () -> Unit = {}
        override suspend fun clear() { onClear(); snapshots.clear() }
    }

    class FakeServer : ScriptRuntime() {

        val reachable = CompletableDeferred<Unit>()
        val catchUpAfter = CompletableDeferred<Int?>()
        val revoked = CompletableDeferred<Unit>()
        override suspend fun awaitInvalid(credential: Credential) { revoked.await() }

        override suspend fun handle(request: ScriptRequest) {
            when (request.method) {
                Bootstrap.name -> reply(request, Bootstrap, bootstrapResult("token", "Home", capabilities = ServerCapabilities("home"), management = false))
                DeviceOperations.Presence.name -> reply(request, DeviceOperations.Presence, Unit)
                AgentOperations.List.name -> reply(request, AgentOperations.List, listOf(AgentInfo(AgentId("agent"), "Live", "none")))
                SessionOperations.List.name -> reply(request, SessionOperations.List, SessionPage(listOf(SessionInfo(SessionId("session"), AgentId("agent"), "Live chat")), false))
                SessionOperations.Subscribe.name -> {
                    catchUpAfter.complete(ProtocolJson.decodeFromJsonElement(SessionOperations.Subscribe.params, request.params).after)
                    reply(request, SessionOperations.Subscribe, Unit)
                }
                RoutineOperations.List.name -> reply(request, RoutineOperations.List, emptyList())
                else -> request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
            }
        }

        private suspend fun <P, R> reply(request: ScriptRequest, method: RequestType<P, R>, result: R) {
            request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(method.result, result)))
        }

        override suspend fun close() { frames.close() }
    }
}

val ClientCacheTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ClientCacheTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("files keep snapshots per server and drop other catalog majors") {
            with(it) {
                val dir = temporaryDirectories.create("client-cache").toFile()
                try {
                    val cache = deviceCache(dir.path)
                    cache.write(url, cached)
                    cache.write("http://other", cached.copy(syncedAt = 2_000))
                    assertEquals(cached, deviceCache(dir.path).read(url))
                    assertEquals(2_000, cache.read("http://other")?.syncedAt)
                    cache.write(url, cached.copy(catalogMajor = CatalogVersion.Current - 1))
                    assertNull(cache.read(url))
                    cache.write(url, cached.copy(schema = 0))
                    assertNull(cache.read(url))
                    cache.clear()
                    assertNull(cache.read("http://other"))
                    assertTrue(dir.listFiles().isNullOrEmpty())
                } finally { dir.deleteRecursively() }
            }
        }

        test("a cached server shows offline then catches up from what it holds") {
            with(it) {
                val server = FakeServer()
                val attempts = Channel<Unit>(Channel.UNLIMITED)
                withApp(transport = { attempts.send(Unit); if (server.reachable.isCompleted) server else throw java.io.IOException("Unreachable") }) { app, cache ->
                    withTimeout(10_000) {
                        val offline = app.state.first { it.connection is Connection.Ready }
                        assertFalse(offline.online)
                        assertEquals(1_000, offline.syncedAt)
                        assertEquals(listOf("Cached"), offline.agents.map { it.name })
                        assertEquals(listOf("Cached chat"), offline.sessions.lists[AgentId("agent")]?.sessions?.map { it.title })
                        assertEquals(2, offline.sessions.sessions[SessionId("session")]?.entries?.size)

                        attempts.receive()
                        server.reachable.complete(Unit)
                        val online = app.state.first { it.online && it.agents.firstOrNull()?.name == "Live" }
                        assertTrue(online.connection is Connection.Ready)
                        assertEquals(2, server.catchUpAfter.await())
                        val saved = cache.writes.first { all -> all.any { it.agents.firstOrNull()?.name == "Live" } }.last()
                        assertTrue(saved.syncedAt > 1_000)
                        assertEquals(2, saved.sessions[SessionId("session")]?.entries?.size)
                    }
                }
            }
        }

        test("a revoked credential removes the cache and clears the connection") {
            with(it) {
                val server = FakeServer()
                withApp(transport = { server }) { app, cache ->
                    withTimeout(10_000) {
                        app.state.first { it.online }
                        server.revoked.complete(Unit)
                        val state = app.state.first { it.connection is Connection.Unpaired }
                        assertFalse(state.online)
                        assertTrue(state.sessions.sessions.isEmpty())
                        assertNull(cache.snapshots["home"])
                        assertNull((state.connection as Connection.Unpaired).server?.token)
                    }
                }
            }
        }

        test("reset removes servers credentials preferences and cached data") {
            with(it) {
                withApp(transport = { awaitCancellation() }) { app, cache ->
                    app.state.first { it.connection is Connection.Ready }
                    app.resetDevice().join()
                    val state = app.state.value
                    assertIs<Connection.Unpaired>(state.connection)
                    assertTrue(state.onboarding)
                    assertEquals(1, state.firstRun)
                    assertTrue(state.servers.isEmpty())
                    assertTrue(state.agents.isEmpty())
                    assertTrue(cache.snapshots.isEmpty())
                }
            }
        }

        test("reset never shows ready once the server is closed") {
            with(it) {
                withApp(transport = { awaitCancellation() }) { app, cache ->
                    app.state.first { it.connection is Connection.Ready }
                    var duringReset: Connection? = null
                    cache.onClear = { duringReset = app.state.value.connection }
                    app.resetDevice().join()
                    assertNotNull(duringReset)
                    assertFalse(duringReset is Connection.Ready)
                }
            }
        }
    }
}
