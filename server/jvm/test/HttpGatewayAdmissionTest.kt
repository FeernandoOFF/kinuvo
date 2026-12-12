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
import kinuvo.testing.RealTime
import kinuvo.testing.harness.TemporaryDirectories
import kotlin.test.assertEquals
import kotlinx.io.files.Path

val HttpGatewayAdmissionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("the gateway is off by default and keeps the listener's origin rules when on") {
        TemporaryDirectories().use { temporary ->
            val off = JvmServerHost(JvmAgentRuntime(Path(temporary.create("gateway-off").toString())))
            val on = JvmServerHost(JvmAgentRuntime(Path(temporary.create("gateway-on").toString())), httpGateway = true)
            val http = HttpClient()
            try {
                val offPort = off.start("127.0.0.1", 0, schedule = false)
                assertEquals(HttpStatusCode.NotFound, http.post("http://127.0.0.1:$offPort/operations/agents.list").status)

                val port = on.start("127.0.0.1", 0, schedule = false)
                val token = requireNotNull(on.auth.authenticate("phone", null, on.auth.currentPairingCode()))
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
            } finally {
                http.close()
                on.stop()
                off.stop()
            }
        }
    }
}
