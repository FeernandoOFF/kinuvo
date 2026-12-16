// A real listener on loopback: the admission check reads the peer address and headers the engine reports.
@file:RealTime

package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.testing.RealTime
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.device.TailcatPayload
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kinuvo.server.plugin.TailcatServing
import kinuvo.server.plugin.TailcatTunnel
import kinuvo.server.plugin.TailcatInvite
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlinx.io.files.Path

private class BootstrapTunnel : TailcatServing {
    var port = 0
    var token: String? = null
    private val codes = HashSet<String>()
    override fun serve(state: Path, port: Int, name: String): TailcatTunnel {
        this.port = port
        return object : TailcatTunnel {
            override fun invite(code: String, payload: String, ttlSeconds: Int, boundPhones: Set<String>): TailcatInvite {
                codes += code
                token = ProtocolJson.decodeFromString(TailcatPayload.serializer(), payload).link
                return object : TailcatInvite {
                    override val text = "kinuvo1:$code"
                    override val expiresAt = 4_000_000_000L
                    override val open = true
                    override fun close() = Unit
                }
            }
            override fun phoneOf(code: String) = "phone-key".takeIf { code in codes }
            override fun peerAt(port: Int) = "phone-key"
            override fun revoke(phone: String) = Unit
            override fun close() = Unit
        }
    }
    override fun reset(state: Path) = Unit
    override fun revoke(state: Path, phone: String) = Unit
}

val HttpGatewayAdmissionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("only bootstrap on the tunnel listener binds an invited grant phone") {
        TemporaryDirectories().use { temporary ->
            val tunnel = BootstrapTunnel()
            val host = JvmServerHost(JvmAgentRuntime(Path(temporary.create("gateway-tunnel").toString())), tailcat = tunnel)
            val http = HttpClient()
            try {
                val port = host.start("127.0.0.1", 0, schedule = false)
                host.shareTailcat(true)
                val oldToken = host.runtime.remoteLinks.grant(ExposureGrant("friend", setOf(AgentId("default"))))
                assertIs<Outcome.Ok<*>>(host.runtime.operations.invoke(ExecutionOperations.Invite.name,
                    ProtocolJson.encodeToJsonElement(ExecutionRef.serializer(), ExecutionRef("friend")), Credential(host.auth.sessionToken())))
                val token = requireNotNull(tunnel.token)
                suspend fun bootstrap(at: Int, origin: String? = null, credential: String = token) = http.post("http://127.0.0.1:$at/auth/device") {
                    bearerAuth(credential); setBody(ProtocolJson.encodeToString(BootstrapParams.serializer(), BootstrapParams("linked")))
                    origin?.let { header("Origin", it) }
                }
                assertEquals(HttpStatusCode.Unauthorized, bootstrap(port, credential = oldToken).status)
                assertEquals(HttpStatusCode.OK, bootstrap(port).status)
                assertNull(host.runtime.remoteLinks.grant("friend")?.phone)
                assertEquals(HttpStatusCode.Forbidden, bootstrap(tunnel.port, "http://127.0.0.1:${tunnel.port}").status)
                assertEquals(HttpStatusCode.OK, bootstrap(tunnel.port).status)
                assertEquals("phone-key", host.runtime.remoteLinks.grant("friend")?.phone)
            } finally { http.close(); host.stop() }
        }
    }

    test("the gateway is always mounted and keeps the listener's origin rules") {
        TemporaryDirectories().use { temporary ->
            val host = JvmServerHost(JvmAgentRuntime(Path(temporary.create("gateway").toString())))
            val http = HttpClient()
            try {
                val port = host.start("127.0.0.1", 0, schedule = false)
                val token = requireNotNull(host.auth.authenticate("phone", null, host.auth.currentPairingCode()))
                suspend fun list(origin: String?) = http.post("http://127.0.0.1:$port/operations/agents.list") {
                    bearerAuth(token)
                    origin?.let { header("Origin", it) }
                    setBody("{}")
                }.status
                assertEquals(HttpStatusCode.OK, list(null))
                assertEquals(HttpStatusCode.OK, list("http://127.0.0.1:$port"))
                assertEquals(HttpStatusCode.Forbidden, list("https://attacker.example"))
                assertEquals(HttpStatusCode.Forbidden, http.get("http://127.0.0.1:$port/events") { bearerAuth(token); header("Origin", "https://attacker.example") }.status)
                assertEquals(HttpStatusCode.Unauthorized, http.post("http://127.0.0.1:$port/operations/agents.list") { setBody("{}") }.status)
                for (route in listOf("auth/device", "catalog")) {
                    val response = if (route == "catalog") http.get("http://127.0.0.1:$port/$route") {
                        bearerAuth(token); header(CatalogVersion.Header, CatalogVersion.Current); header("Origin", "https://attacker.example")
                        header("X-Forwarded-Proto", "https"); header("X-Forwarded-Host", "attacker.example")
                    } else http.post("http://127.0.0.1:$port/$route") {
                        bearerAuth(token); setBody("{}"); header("Origin", "https://attacker.example")
                        header("X-Forwarded-Proto", "https"); header("X-Forwarded-Host", "attacker.example")
                    }
                    assertEquals(HttpStatusCode.Forbidden, response.status, route)
                }
                assertEquals(HttpStatusCode.OK, http.get("http://127.0.0.1:$port/catalog") { bearerAuth(token); header(CatalogVersion.Header, CatalogVersion.Current) }.status)
            } finally {
                http.close()
                host.stop()
            }
        }
    }
}
