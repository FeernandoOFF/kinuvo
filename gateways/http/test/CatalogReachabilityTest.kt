// Real loopback sockets: Ktor's test engine hands its client a response only once the response completes.
@file:RealTime

package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.operation.OperationKind
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.testing.RealTime
import kinuvo.testing.server.TestServer
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext

/** The message [server.core]'s `AccessError.UnknownMethod` wires for a method the route table never bound. */
private fun unboundMethod(name: String) = "Unknown method $name"

val CatalogReachabilityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("every catalog query and command is reachable through the gateway, and Management is enforced") {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        val server = TestServer.start()
        val gateway = HttpGateway(server.runtime.operations, scope)
        val listener = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { httpGateway { gateway } } }.startSuspend()
        val http = HttpClient(ClientCIO)
        try {
            val url = "http://127.0.0.1:${listener.engine.resolvedConnectors().first().port}"
            // The first pairing on a fresh Server is the Owner (Management); the second is a plain Device (ADR 0052).
            val management = server.pairDevice("manager")
            val device = server.pairDevice("phone")

            suspend fun ask(name: String, token: String): WireError? {
                val response = http.post("$url/operations/$name") { bearerAuth(token); setBody("{}") }
                return if (response.status == HttpStatusCode.OK) null else ProtocolJson.decodeFromString(WireError.serializer(), response.bodyAsText())
            }

            // A Device without Management hears "Unknown method" for anything outside its reach (ADR 0051's refusal rule),
            // so only operations a Management or Device credential can legitimately name are swept here; the lone
            // Link-only operation (execution.remote.call) is exercised with a Link credential in WireErrorsTest instead.
            // voice.cancel answers from ServerRuntime itself, cancelling a job tracked on that one WebSocket connection; it
            // never reaches routes.dispatch, so it isn't servable from a stateless gateway call until ADR 0053 step 4.
            val requests = Catalog.operations.filter { it.kind == OperationKind.Query || it.kind == OperationKind.Command }
                .filter { it.name != VoiceOperations.Cancel.name }
                .filter { it.capabilities.isEmpty() || Capability.Device in it.capabilities || Capability.Management in it.capabilities }
            assertTrue(requests.isNotEmpty())

            requests.forEach { operation ->
                val error = ask(operation.name, management)
                assertFalse(error?.message == unboundMethod(operation.name), "${operation.name} is in the catalog but not bound in the route table")

                if (Capability.Management in operation.capabilities) {
                    val refused = ask(operation.name, device)
                    assertTrue(refused?.code == WireErrorCode.Forbidden, "${operation.name} needs Management, but a Device-only caller got $refused")
                }
            }
        } finally {
            http.close()
            scope.cancel()
            listener.stopSuspend(0, 0)
            server.stop()
        }
    }
}
