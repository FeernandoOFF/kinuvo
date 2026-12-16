@file:RealTime

package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.parameter
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.connection.BrowserSessionParams
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.runtime.BrowserAuth
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.server.ConnectionSecurity
import kinuvo.server.DeviceAuth
import kinuvo.server.NetworkSecurity
import kinuvo.testing.RealTime
import kinuvo.testing.TEST_EPOCH_MILLIS
import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private class BrowserGateway(val host: JvmServerHost, val http: HttpClient, val url: String, val time: AtomicLong) {
    fun HttpRequestBuilder.browser(cookie: String?, origin: String? = "https://kinuvo.example.com", client: String? = "1", forwarded: String = "kinuvo.example.com", proto: String = "https") {
        origin?.let { header(HttpHeaders.Origin, it) }
        header("X-Forwarded-Proto", proto)
        header("X-Forwarded-Host", forwarded)
        client?.let { header(BrowserAuth.ClientHeader, it) }
        cookie?.let { header(HttpHeaders.Cookie, it) }
    }

    suspend fun exchange(path: String, cookie: String? = null, params: BrowserSessionParams = BrowserSessionParams("browser")) = http.post("$url/auth/$path") {
        browser(cookie)
        setBody(ProtocolJson.encodeToString(BrowserSessionParams.serializer(), params))
    }

    suspend fun pair(): String {
        val response = exchange("session", params = BrowserSessionParams("browser", pairingCode = host.auth.currentPairingCode()))
        assertEquals(HttpStatusCode.NoContent, response.status)
        assertEquals("", response.bodyAsText())
        val cookie = assertNotNull(response.headers[HttpHeaders.SetCookie])
        assertTrue(cookie.contains("HttpOnly", true) && cookie.contains("Secure", true) && cookie.contains("SameSite=Strict", true))
        return cookie.substringBefore(';')
    }
}

private suspend fun browserGateway(network: NetworkSecurity = NetworkSecurity("https://kinuvo.example.com"), block: suspend BrowserGateway.() -> Unit) {
    TemporaryDirectories().use { temporary ->
        val time = AtomicLong(TEST_EPOCH_MILLIS)
        val host = JvmServerHost(JvmAgentRuntime(Path(temporary.create("gateway-browser").toString())),
            auth = DeviceAuth { Instant.fromEpochMilliseconds(time.get()) }, network = network, security = ConnectionSecurity(validationIntervalMillis = 100))
        val http = HttpClient { install(SSE) }
        try {
            val port = java.net.ServerSocket(0).use { it.localPort }
            host.start("127.0.0.1", port, schedule = false)
            BrowserGateway(host, http, "http://127.0.0.1:$port", time).block()
        } finally { http.close(); host.stop() }
    }
}

val HttpGatewayBrowserTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("browser exchanges require the catalog major before issuing or rotating credentials") {
        browserGateway {
            val code = host.auth.currentPairingCode()
            val missing = http.post("$url/auth/session") {
                browser(null)
                setBody("""{"device":"browser","pairingCode":"$code"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, missing.status)
            assertNull(missing.headers[HttpHeaders.SetCookie])
            val mismatch = exchange("session", params = BrowserSessionParams("browser", pairingCode = code, catalogMajor = CatalogVersion.Current + 1))
            assertEquals(HttpStatusCode.Conflict, mismatch.status)
            assertEquals(WireErrorCode.ProtocolMismatch, ProtocolJson.decodeFromString(WireError.serializer(), mismatch.bodyAsText()).code)
            assertNull(mismatch.headers[HttpHeaders.SetCookie])
            assertEquals(code, host.auth.currentPairingCode())
            val cookie = pair()
            val refused = exchange("rotate", cookie, BrowserSessionParams("browser", catalogMajor = CatalogVersion.Current + 1))
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertNull(refused.headers[HttpHeaders.SetCookie])
            assertEquals(HttpStatusCode.NoContent, exchange("session", cookie).status)
        }
    }

    test("cookies require the client header on every gateway route and cannot mix with bearer auth") {
        browserGateway {
            val cookie = pair()
            val routes = listOf(HttpMethod.Get to "catalog", HttpMethod.Post to "operations/agents.list", HttpMethod.Get to "events", HttpMethod.Post to "device-calls/missing")
            for ((method, path) in routes) {
                for ((client, credential, bearer) in listOf(
                    Triple(null, cookie, false), Triple("2", cookie, false),
                    Triple("1", null, false), Triple("1", cookie, true),
                )) {
                    val expected = if (credential == null) HttpStatusCode.Unauthorized else HttpStatusCode.Forbidden
                    val response = http.request("$url/$path") {
                        this.method = method
                        browser(credential, client = client)
                        if (bearer) header(HttpHeaders.Authorization, "Bearer ${host.auth.sessionToken()}")
                        header(CatalogVersion.Header, CatalogVersion.Current)
                        if (method == HttpMethod.Post) setBody("{}")
                    }
                    assertEquals(expected, response.status, path)
                    assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
                    assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials])
                }
            }
            val catalog = http.request("$url/catalog") { browser(cookie, origin = null); header(CatalogVersion.Header, CatalogVersion.Current) }
            assertEquals(HttpStatusCode.OK, catalog.status)
            assertFalse(catalog.bodyAsText().contains(cookie.substringAfter('=')))
            assertEquals(HttpStatusCode.OK, http.post("$url/operations/agents.list") { browser(cookie); setBody("{}") }.status)
            assertEquals(HttpStatusCode.NotFound, http.post("$url/device-calls/missing") { browser(cookie); setBody("""{"generation":1,"result":{}}""") }.status)
            for (path in listOf("auth/device", "agui/agents/default/sessions/missing")) {
                for (bearer in listOf(false, true)) {
                    assertEquals(HttpStatusCode.Forbidden, http.post("$url/$path") {
                        browser(cookie); if (bearer) header(HttpHeaders.Authorization, "Bearer ${host.auth.sessionToken()}"); setBody("{}")
                    }.status)
                }
            }
            val refused = http.post("$url/operations/device.rotateToken") { browser(cookie); setBody("{}") }
            assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
            assertEquals(DeviceError.BrowserCredentials.message, ProtocolJson.decodeFromString(WireError.serializer(), refused.bodyAsText()).message)
            assertTrue(host.auth.valid(cookie.substringAfter('=')))
            val native = http.post("$url/operations/device.rotateToken") {
                header(HttpHeaders.Authorization, "Bearer ${cookie.substringAfter('=')}"); setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, native.status)
        }
    }

    test("cross origin requests preflights and forged proxy headers are refused") {
        browserGateway {
            val cookie = pair()
            for ((method, path) in listOf(HttpMethod.Post to "operations/agents.list", HttpMethod.Get to "catalog", HttpMethod.Get to "events", HttpMethod.Post to "auth/session", HttpMethod.Post to "auth/rotate")) {
                val response = http.request("$url/$path") { this.method = method; browser(cookie, origin = "https://attacker.example"); setBody("{}") }
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
            }
            for (path in listOf("catalog", "events", "operations/agents.list", "device-calls/missing", "auth/session", "auth/rotate", "auth/device", "agui/agents/default/sessions/missing")) {
                val response = http.request("$url/$path") {
                    method = HttpMethod.Options
                    header(HttpHeaders.Origin, "https://attacker.example")
                    header(HttpHeaders.AccessControlRequestMethod, "POST")
                    header(HttpHeaders.AccessControlRequestHeaders, BrowserAuth.ClientHeader)
                }
                assertEquals(HttpStatusCode.Forbidden, response.status, path)
                assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
                assertNull(response.headers[HttpHeaders.AccessControlAllowCredentials])
            }
            for (origin in listOf(null, "https://kinuvo.example.com")) {
                for ((forwarded, proto) in listOf("attacker.example" to "https", "kinuvo.example.com" to "http")) {
                    assertEquals(HttpStatusCode.Forbidden, http.request("$url/catalog") {
                        browser(cookie, origin, forwarded = forwarded, proto = proto); header(CatalogVersion.Header, CatalogVersion.Current)
                    }.status)
                }
            }
        }
        browserGateway(NetworkSecurity("https://kinuvo.example.com", trustedProxies = emptySet())) {
            assertEquals(HttpStatusCode.Forbidden, exchange("session", params = BrowserSessionParams("browser", pairingCode = host.auth.currentPairingCode())).status)
        }
    }

    test("session and rotation exchanges require the client header and rotation requires only the cookie") {
        browserGateway {
            val cookie = pair()
            for (path in listOf("session", "rotate")) {
                for (client in listOf(null, "2")) assertEquals(HttpStatusCode.Forbidden, http.post("$url/auth/$path") {
                    browser(cookie, client = client); setBody(ProtocolJson.encodeToString(BrowserSessionParams.serializer(), BrowserSessionParams("browser")))
                }.status)
                assertEquals(HttpStatusCode.Forbidden, http.post("$url/auth/$path") {
                    browser(cookie); header(HttpHeaders.Authorization, "Bearer ${cookie.substringAfter('=')}"); setBody("{}")
                }.status)
            }
            assertEquals(HttpStatusCode.Unauthorized, exchange("rotate").status)
            assertEquals(HttpStatusCode.NoContent, exchange("session", cookie).status)
            assertNull(exchange("session", cookie).headers[HttpHeaders.SetCookie])
            assertEquals(HttpStatusCode.Forbidden, http.post("$url/operations/agents.list") { browser(cookie, origin = null); setBody("{}") }.status)
            val rotated = exchange("rotate", cookie)
            assertEquals(HttpStatusCode.NoContent, rotated.status)
            assertEquals("", rotated.bodyAsText())
            assertNotNull(rotated.headers[HttpHeaders.SetCookie])
            assertEquals(HttpStatusCode.Unauthorized, exchange("rotate", cookie).status)
        }
    }

    for (expiry in listOf(false, true)) test("${if (expiry) "expiry" else "rotation"} closes idle and resumed cookie streams") {
        browserGateway {
            val cookie = pair()
            coroutineScope {
                val openings = Channel<StreamOpened>(Channel.UNLIMITED)
                val snapshots = Channel<Unit>(Channel.UNLIMITED)
                val closed = CompletableDeferred<WireError>()
                suspend fun connect(position: String? = null) = http.sse("$url/events", request = {
                    browser(cookie, origin = null)
                    parameter(StreamEvents.ViewsParameter, """[{"id":"sessions","operation":"sessions.view","params":{"agentId":"default"}}]""")
                    position?.let { header(HttpHeaders.LastEventID, it) }
                }) {
                    incoming.collect { event -> when (event.event) {
                        StreamEvents.Opened -> openings.send(ProtocolJson.decodeFromString(StreamOpened.serializer(), event.data!!))
                        StreamEvents.Snapshot -> snapshots.send(Unit)
                        StreamEvents.Closed -> closed.complete(ProtocolJson.decodeFromString(WireError.serializer(), event.data!!))
                    } }
                }
                val first = async { connect() }
                val opened = withTimeout(5_000) { openings.receive() }
                withTimeout(5_000) { snapshots.receive() }
                first.cancelAndJoin()
                val resumed = async { connect(StreamPosition(opened.stream, 0).toString()) }
                assertTrue(withTimeout(5_000) { openings.receive() }.resumed)
                withTimeout(5_000) { snapshots.receive() }
                if (expiry) time.addAndGet(91.days.inWholeMilliseconds)
                else assertEquals(HttpStatusCode.NoContent, exchange("rotate", cookie).status)
                assertEquals(WireErrorCode.Unauthenticated, withTimeout(5_000) { closed.await() }.code)
                withTimeout(5_000) { resumed.await() }
                assertEquals(HttpStatusCode.Unauthorized, http.request("$url/events") { browser(cookie, origin = null); header(HttpHeaders.LastEventID, StreamPosition(opened.stream, 0)) }.status)
            }
        }
    }
}
