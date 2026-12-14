@file:RealTime

package kinuvo.server.embedded

import kinuvo.protocol.agent.AgentOperations
import kinuvo.testing.RealTime
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpMethod
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kinuvo.client.HttpTransport
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.runtime.BrowserAuth
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SessionsParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.server.NetworkSecurity
import kinuvo.testing.testNow

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.deleteTree
import kinuvo.server.devices.*
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.testing.harness.*

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
import kinuvo.server.store.*
import kinuvo.protocol.*
import kinuvo.protocol.device.*
import kinuvo.protocol.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.*
import kotlin.uuid.Uuid
import kinuvo.server.DeviceAuth

/** The phone's Server shared on the network, which needs the JVM and Android listener. */
private class SharedServerTestFixture {
    val home = Path(SystemTemporaryDirectory, "kinuvo-shared-${Uuid.random()}")
    inner class ProviderFixture : TestModelProvider  {
        override val id = "test"
        override suspend fun models() = listOf(ModelInfo("local"))
        override fun model(config: AgentConfig) = scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("Reply."), StreamFrame.End()) }
    }
    val provider = ProviderFixture()

    fun cleanup() { deleteTree(home) }
}

val SharedServerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SharedServerTestFixture() } closeWith { cleanup() } asContextForEach {
        test("other devices pair over the network while the app keeps its own connection") {
            with(it) {
                withTimeout(10_000) {
                    val auth = DeviceAuth { testNow() }
                    val server = EmbeddedServerHost.create(home, listOf(provider), continuous = true, peers = { SharedPeers(it, auth) }, modelSources = { listOf(provider) })
                    val listener = server.listener(auth)
                    val port = listener.start("127.0.0.1", listOf(0))
                    val app = KinuvoClient("local://kinuvo", "Pixel", token = server.token, transport = DirectTransport(server.runtime.operations, server.token, backgroundScoped = true), deviceTools = { setOf(DeviceToolKind.Computer) })
                    val http = HttpClient()
                    var remote: KinuvoClient? = null
                    try {
                        val connected = app.connect()
                        assertEquals("this-device", connected.deviceId)
                        assertTrue(app.lastConnect!!.management)
                        val code = app.call(DeviceOperations.Pairing, PairingParams()).code
                        remote = KinuvoClient("http://127.0.0.1:$port", "Laptop", pairingCode = code, transport = HttpTransport("http://127.0.0.1:$port", "", http)).also { it.connect() }
                        assertEquals("default", remote.call(AgentOperations.List, Unit).single().id.value)
                        assertEquals(listOf("Laptop"), app.call(DeviceOperations.Paired, Unit).map { it.name })
                        assertEquals(listOf("Pixel"), server.runtime.harness.computers.list().map { it.name })
                        auth.pairable = false
                        assertFailsWith<IllegalStateException> { app.call(DeviceOperations.Pairing, PairingParams()) }
                    } finally { remote?.dispose(); app.dispose(); http.close(); listener.stop(); server.close() }
                }
            }
        }

        test("the LAN listener serves HTTP bootstrap commands and live views beside the direct app connection") {
            with(it) {
                withTimeout(10_000) {
                    val auth = DeviceAuth { testNow() }
                    val server = EmbeddedServerHost.create(home, listOf(provider), continuous = true, peers = { SharedPeers(it, auth) }, modelSources = { listOf(provider) })
                    val listener = server.listener(auth)
                    val http = HttpClient()
                    val port = listener.start("0.0.0.0", listOf(0))
                    val app = KinuvoClient("local://kinuvo", "Pixel", token = server.token, transport = DirectTransport(server.runtime.operations, server.token, backgroundScoped = true))
                    val transport = HttpTransport("http://127.0.0.1:$port", "", http)
                    try {
                        app.connect()
                        val code = app.call(DeviceOperations.Pairing, PairingParams()).code
                        val connected = transport.bootstrap(BootstrapParams("Laptop", code))
                        assertTrue(auth.valid(connected.token))
                        assertEquals(listOf("default"), transport.call(AgentOperations.List, Unit).map { it.id.value })
                        assertEquals(listOf("Laptop"), app.call(DeviceOperations.Paired, Unit).map { it.name })
                        val view = transport.watch(SessionOperations.Sessions, SessionListParams(AgentId("default")), SessionPage::apply)
                        val streaming = launch { transport.run() }
                        try {
                            view.state.filterNotNull().first()
                            val session = transport.call(SessionOperations.Create, AgentRef(AgentId("default")))
                            view.state.filterNotNull().first { page -> page.sessions.any { it.id == session.id } }
                            assertEquals(session.id, app.call(SessionOperations.List, SessionsParams(AgentId("default"))).sessions.single().id)
                        } finally { streaming.cancelAndJoin(); view.close() }
                    } finally { transport.close(); http.close(); app.close(); listener.stop(); server.close() }
                }
            }
        }

        test("the remote-only listener serves native HTTP and refuses browsers") {
            with(it) {
                withTimeout(10_000) {
                    val auth = DeviceAuth { testNow() }
                    val server = EmbeddedServerHost.create(home, listOf(provider), peers = { SharedPeers(it, auth) }, modelSources = { listOf(provider) })
                    val listener = server.listener(auth, NetworkSecurity(trustedProxies = emptySet()), remoteOnly = true)
                    val http = HttpClient()
                    val port = listener.start("127.0.0.1", emptyList())
                    val url = "http://127.0.0.1:$port"
                    val transport = HttpTransport(url, "", http)
                    try {
                        val connected = transport.bootstrap(BootstrapParams("Laptop", auth.currentPairingCode()))
                        assertEquals(listOf("default"), transport.call(AgentOperations.List, Unit).map { it.id.value })
                        val view = transport.watch(SessionOperations.Sessions, SessionListParams(AgentId("default")), SessionPage::apply)
                        val streaming = launch { transport.run(retry = false) }
                        try { view.state.filterNotNull().first() }
                        finally { streaming.cancelAndJoin(); view.close() }
                        assertEquals(HttpStatusCode.OK, http.get("$url/catalog") {
                            bearerAuth(connected.token); header(CatalogVersion.Header, CatalogVersion.Current)
                        }.status)
                        for (path in listOf("catalog", "events", "operations/agents.list", "auth/device", "device-calls/missing", "agui/agents/default/sessions/missing")) {
                            for (browser in listOf("origin", "cookie", "cookie-and-bearer", "proxy-browser")) {
                                val response = http.request("$url/$path") {
                                    method = if (path in listOf("catalog", "events")) HttpMethod.Get else HttpMethod.Post
                                    if (browser != "cookie") bearerAuth(connected.token)
                                    header(CatalogVersion.Header, CatalogVersion.Current)
                                    if (method == HttpMethod.Post) setBody("{}")
                                    when (browser) {
                                        "origin" -> header(HttpHeaders.Origin, url)
                                        "cookie", "cookie-and-bearer" -> {
                                            header(HttpHeaders.Cookie, "${BrowserAuth.Cookie}=${connected.token}")
                                            header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                                        }
                                        "proxy-browser" -> {
                                            header(HttpHeaders.Origin, "https://kinuvo.example.com")
                                            header("X-Forwarded-Proto", "https")
                                            header("X-Forwarded-Host", "kinuvo.example.com")
                                        }
                                    }
                                }
                                assertEquals(HttpStatusCode.Forbidden, response.status, "$path $browser")
                            }
                        }
                        for (path in listOf("auth/session", "auth/rotate")) assertEquals(HttpStatusCode.Forbidden, http.post("$url/$path") {
                            header(HttpHeaders.Origin, url)
                            header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                            setBody("{}")
                        }.status)
                        assertEquals(HttpStatusCode.OK, http.post("$url/operations/agents.list") { bearerAuth(connected.token); setBody("{}") }.status)
                    } finally { transport.close(); http.close(); listener.stop(); server.close() }
                }
            }
        }
    }
}
