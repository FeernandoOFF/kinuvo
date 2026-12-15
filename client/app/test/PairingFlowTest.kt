@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.connection.ConnectionOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.navigation.*
import androidx.lifecycle.ViewModelStore
import kinuvo.protocol.device.Links
import kinuvo.protocol.device.PairLink
import kinuvo.client.TailcatForwarder
import kinuvo.client.TailcatForward
import kinuvo.client.TailcatPairing
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.device.*
import kinuvo.protocol.connection.ConnectParams
import kinuvo.protocol.connection.ConnectResult
import kinuvo.protocol.capability.ServerCapabilities
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlin.test.*

private class PairingFlowTestFixture {
    inner class UnsupportedFixture : TailcatForwarder  {
        override val supported = false
        override suspend fun pair(invite: String, device: String): TailcatPairing = error("Must not pair")
        override suspend fun open(link: String): TailcatForward = error("Must not open")
    }
    val unsupported = UnsupportedFixture()

    inner class ReaderFixture : DeviceReader  {
        override val kinds = emptyList<String>()
        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
        override fun read(requestJson: String, completion: (String) -> Unit) = error("Not used")
    }
    val reader = ReaderFixture()
}

val PairingFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { PairingFlowTestFixture() } asContextForEach {
        test("unsupported tailcat link and paste show an error", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    val prefs = MemoryPreferences()
                    val access = DeviceAccess(prefs, reader)
                    val owner = ConnectedServer(Notifications(emptyList()), access)
                    val app = AppViewModel(Servers(prefs, credentials = prefs.credentials, tailcat = unsupported), Device("test"), owner, access)
                    val store = ViewModelStore().also { it.put("app", app) }
                    try {
                        val invite = "kinuvo1:" + "a".repeat(140)
                        app.openPairLink(PairLink(invite, ""))
                        assertTrue(assertIs<Connection.Unpaired>(app.state.value.connection).error!!.contains("not supported"))
                        app.pair(invite, "")
                        advanceUntilIdle()
                        assertTrue(assertIs<Connection.Unpaired>(app.state.value.connection).error!!.contains("not supported"))
                        assertTrue(app.state.value.servers.isEmpty())
                    } finally { store.clearAndJoin(); owner.close(); Dispatchers.resetMain() }
                }
            }
        }

        test("independent sharing transitions and errors", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    val prefs = MemoryPreferences()
                    var fail = false
                    var reset = false
                    val sharing = object : ServerSharing {
                        override var enabled = false
                        override suspend fun share(enabled: Boolean) { delay(100); if (fail) error("failed"); this.enabled = enabled }
                        override suspend fun reset() { delay(100); reset = true }
                    }
                    val embedded = object : EmbeddedServer {
                        override suspend fun endpoint(): Endpoint = error("Not used")
                        override val sharingOptions = mapOf(SharingOption.Tailcat to sharing)
                    }
                    val access = DeviceAccess(prefs, reader)
                    val owner = ConnectedServer(Notifications(emptyList()), access)
                    val app = AppViewModel(Servers(prefs, embedded, prefs.credentials), Device("test"), owner, access)
                    val store = ViewModelStore().also { it.put("app", app) }
                    try {
                        app.shareTailcat(true)
                        assertEquals(SharingState.Starting, app.state.value.sharingOptions[SharingOption.Tailcat])
                        advanceUntilIdle()
                        assertEquals(SharingState.On, app.state.value.sharingOptions[SharingOption.Tailcat])
                        assertEquals(SharingState.Unavailable, app.state.value.sharingOptions[SharingOption.Lan])
                        app.resetTailcat(); advanceUntilIdle(); assertTrue(reset)
                        app.shareTailcat(false); advanceUntilIdle()
                        assertEquals(SharingState.Off, app.state.value.sharingOptions[SharingOption.Tailcat])
                        fail = true
                        app.shareTailcat(true); advanceUntilIdle()
                        assertEquals(SharingState.Error("failed"), app.state.value.sharingOptions[SharingOption.Tailcat])
                    } finally { store.clearAndJoin(); owner.close(); Dispatchers.resetMain() }
                }
            }
        }

        test("forgetting uses endpoint connection to revoke") {
            with(it) {
                Dispatchers.setMain(Dispatchers.Unconfined)
                val prefs = MemoryPreferences()
                val methods = mutableListOf<String>()
                val frames = Channel<ServerEvent>(Channel.UNLIMITED)
                val wire = object : ScriptRuntime(frames) {
                    override suspend fun handle(request: ScriptRequest) {
                        methods += request.method
                        val payload = when (request.method) {
                            ConnectionOperations.Connect.name -> ProtocolJson.encodeToJsonElement(ConnectionOperations.Connect.result, ConnectResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                            DeviceOperations.Paired.name -> ProtocolJson.encodeToJsonElement(DeviceOperations.Paired.result, listOf(PairedDeviceInfo("device", "test", "now", current = true)))
                            else -> ProtocolJson.encodeToJsonElement(DeviceOperations.Revoke.result, Unit)
                        }
                        request.complete(Outcome.Ok(payload))
                    }
                    override suspend fun close() { frames.close() }
                }
                val servers = Servers(prefs, credentials = prefs.credentials, sdkTransport = { DirectTransport(wire, "", backgroundScoped = true, dispatcher = Dispatchers.Unconfined) })
                val server = servers.remember(Server.Remote("local:fake"), "token") as Server.Remote
                val access = DeviceAccess(prefs, reader)
                val owner = ConnectedServer(Notifications(emptyList()), access)
                val app = AppViewModel(servers, Device("test"), owner, access)
                val store = ViewModelStore().also { it.put("app", app) }
                try {
                    withTimeout(5_000) { app.forget(server).join() }
                    assertTrue(DeviceOperations.Revoke.name in methods)
                    assertTrue(servers.all.isEmpty())
                    assertNull(app.state.value.notice)
                } finally { store.clearAndJoin(); owner.close(); Dispatchers.resetMain() }
            }
        }

        test("scanning a tailcat invite pairs the tunnel then the device with the code it carries") {
            with(it) {
                Dispatchers.setMain(Dispatchers.Unconfined)
                val prefs = MemoryPreferences()
                val connects = Channel<ConnectParams>(Channel.UNLIMITED)
                val frames = Channel<ServerEvent>(Channel.UNLIMITED)
                val wire = object : ScriptRuntime(frames) {
                    override suspend fun handle(request: ScriptRequest) {
                        val payload = if (request.method == ConnectionOperations.Connect.name) {
                            connects.send(ProtocolJson.decodeFromJsonElement(ConnectionOperations.Connect.params, request.params))
                            ProtocolJson.encodeToJsonElement(ConnectionOperations.Connect.result, ConnectResult("device-token", "Server", capabilities = ServerCapabilities("server"), management = false))
                        } else ProtocolJson.encodeToJsonElement(DeviceOperations.Revoke.result, Unit)
                        request.complete(Outcome.Ok(payload))
                    }
                    override suspend fun close() { frames.close() }
                }
                val invites = mutableListOf<Pair<String, String>>()
                val tunnel = object : TailcatForwarder {
                    override val supported = true
                    override suspend fun pair(invite: String, device: String): TailcatPairing {
                        invites += invite to device
                        return TailcatPairing("private-link", """{"code":"654321"}""", "Kitchen")
                    }
                    override suspend fun open(link: String): TailcatForward = error("Not used")
                }
                val servers = Servers(prefs, credentials = prefs.credentials, sdkTransport = { DirectTransport(wire, "", backgroundScoped = true, dispatcher = Dispatchers.Unconfined) }, tailcat = tunnel)
                val access = DeviceAccess(prefs, reader)
                val owner = ConnectedServer(Notifications(emptyList()), access)
                val app = AppViewModel(servers, Device("test"), owner, access)
                val store = ViewModelStore().also { it.put("app", app) }
                try {
                    val invite = "kinuvo1:" + "a".repeat(140)
                    app.openPairLink(Links.parsePair(Links.tailcatPair(invite))!!)
                    assertEquals(invite, app.state.value.pendingPair?.server)
                    app.pair(invite, "")
                    withTimeout(5_000) { assertEquals("654321", connects.receive().pairingCode) }
                    assertEquals(listOf(invite to "test"), invites)
                    withTimeout(5_000) { app.state.first { it.connection is Connection.Ready } }
                    val saved = servers.all.filterIsInstance<Server.Remote>().single()
                    assertEquals(RemoteTransport.Tailcat, saved.transport)
                    assertEquals("device-token", saved.token)
                    assertEquals("private-link", saved.tailcatLink)
                } finally { store.clearAndJoin(); owner.close(); Dispatchers.resetMain() }
            }
        }

        test("a remembered remote server reconnects without repeating unfinished owner setup", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    val store = ViewModelStore()
                    val prefs = MemoryPreferences()
                    val servers = Servers(prefs, credentials = prefs.credentials)
                    val remote = servers.remember(Server.Remote("http://home:8787"), "token")
                    servers.select(remote)
                    val reader = object : DeviceReader {
                        override val kinds = emptyList<String>()
                        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                        override fun read(requestJson: String, completion: (String) -> Unit) = error("Not used")
                    }
                    val access = DeviceAccess(prefs, reader)
                    val owner = ConnectedServer(Notifications(emptyList()), access)
                    val app = AppViewModel(servers, Device("test"), owner, access)
                    store.put("app", app)
                    try {
                        assertEquals(remote, assertIs<Connection.Connecting>(app.state.value.connection).server)
                        assertFalse(servers.onboardingComplete, "Setup is completed only after a successful connection")
                    } finally { store.clearAndJoin(); owner.close(); runCurrent(); Dispatchers.resetMain() }
                }
            }
        }

        test("automatic tailcat reconnect preserves pairing required until explicit pairing succeeds") {
            with(it) {
                Dispatchers.setMain(Dispatchers.Unconfined)
                val prefs = MemoryPreferences()
                prefs["servers"] = """[{"url":"ws://old/ws","serverId":"old"},{"url":"tailcat:retained","serverId":"retained","transport":"Tailcat"}]"""
                prefs["current"] = "tailcat:retained"
                prefs.credentials.write("ws://old/ws", "old-token")
                prefs.credentials.write("tailcat:retained", "retained-token")
                prefs.credentials.write("tailcat:retained.link", "private-link")
                val connects = Channel<ConnectParams>(Channel.UNLIMITED)
                val servers = Servers(prefs, credentials = prefs.credentials, sdkTransport = { url ->
                    val wire = object : ScriptRuntime() {
                        override suspend fun handle(request: ScriptRequest) {
                            val payload = if (request.method == ConnectionOperations.Connect.name) {
                                connects.send(ProtocolJson.decodeFromJsonElement(ConnectionOperations.Connect.params, request.params))
                                ProtocolJson.encodeToJsonElement(ConnectionOperations.Connect.result, ConnectResult("fresh-token", "Server", capabilities = ServerCapabilities(if (url == "tailcat:retained") "retained" else "paired"), management = false))
                            } else ProtocolJson.encodeToJsonElement(DeviceOperations.Revoke.result, Unit)
                            request.complete(Outcome.Ok(payload))
                        }
                    }
                    DirectTransport(wire, prefs.credentials.read(url).orEmpty(), backgroundScoped = true, dispatcher = Dispatchers.Unconfined)
                })
                val access = DeviceAccess(prefs, reader)
                val owner = ConnectedServer(Notifications(emptyList()), access)
                val app = AppViewModel(servers, Device("test"), owner, access)
                val store = ViewModelStore().also { it.put("app", app) }
                try {
                    withTimeout(5_000) { app.state.first { it.connection is Connection.Ready } }
                    val reconnect = withTimeout(5_000) { connects.receive() }
                    assertEquals("retained-token", reconnect.token)
                    assertNull(reconnect.pairingCode)
                    assertEquals("tailcat:retained", assertIs<Server.Remote>(servers.current).url)
                    assertNull(prefs.credentials.read("ws://old/ws"))
                    assertEquals("private-link", prefs.credentials.read("tailcat:retained.link"))
                    assertTrue(app.state.value.pairingRequired)
                    assertTrue(Servers(prefs, credentials = prefs.credentials).pairingRequired)

                    app.pair("https://paired:443", "123456")
                    withTimeout(5_000) { app.state.first { (it.connection as? Connection.Ready)?.server?.key == "https://paired:443" } }
                    assertEquals("123456", withTimeout(5_000) { connects.receive() }.pairingCode)
                    assertFalse(app.state.value.pairingRequired)
                    assertFalse(Servers(prefs, credentials = prefs.credentials).pairingRequired)
                } finally { store.clearAndJoin(); owner.close(); Dispatchers.resetMain() }
            }
        }

        test("locked credential storage shows an error and preserves server preferences", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    val store = ViewModelStore()
                    val prefs = MemoryPreferences()
                    val saved = """[{"url":"http://home:8787"}]"""
                    prefs["servers"] = saved
                    val credentials = object : DeviceCredentials {
                        override fun read(server: String): String? = error("Secure storage is locked")
                        override fun write(server: String, token: String) = error("Secure storage is locked")
                        override fun delete(server: String) = error("Secure storage is locked")
                    }
                    val notifications = Notifications(emptyList())
                    val reader = object : DeviceReader {
                        override val kinds = emptyList<String>()
                        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                        override fun read(requestJson: String, completion: (String) -> Unit) = error("Not used")
                    }
                    val access = DeviceAccess(prefs, reader)
                    val app = AppViewModel(Servers(prefs, credentials = credentials), Device("test"), ConnectedServer(notifications, access), access)
                    store.put("app", app)
                    try {
                        assertEquals(Route.Connect, app.startRoute)
                        assertEquals("Secure storage is locked", assertIs<Connection.Unpaired>(app.state.value.connection).error)
                        assertEquals(saved, prefs["servers"])
                    } finally { store.clear(); Dispatchers.resetMain() }
                }
            }
        }

        test("pairing link only prefills until the user pairs", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    val store = ViewModelStore()
                    val prefs = MemoryPreferences()
                    val notifications = Notifications(emptyList())
                    val reader = object : DeviceReader {
                        override val kinds = emptyList<String>()
                        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                        override fun read(requestJson: String, completion: (String) -> Unit) = error("Not used")
                    }
                    val access = DeviceAccess(prefs, reader)
                    val app = AppViewModel(Servers(prefs, credentials = prefs.credentials), Device("test"), ConnectedServer(notifications, access), access)
                    store.put("app", app)
                    try {
                        val link = PairLink("https://home.ts.net", "123456")
                        runCurrent()
                        app.openPairLink(checkNotNull(Links.parsePair(Links.pair(link.server, link.code))))
                        assertEquals(link, app.state.value.pendingPair)
                        assertIs<Connection.Unpaired>(app.state.value.connection)
                        assertEquals(emptyList(), app.state.value.servers)
                        app.addServer()
                        assertNull(app.state.value.pendingPair)
                        app.openPairLink(PairLink("javascript://bad", "123456"))
                        assertIs<Connection.Unpaired>(app.state.value.connection)
                        assertNull(app.state.value.pendingPair)
                    } finally {
                        store.clear()
                        Dispatchers.resetMain()
                    }
                }
            }
        }
    }
}
