// Real loopback sockets: Ktor's test engine hands its client a response only once the response completes.
@file:RealTime

package kinuvo.gateways.http

import kinuvo.testing.fixedSources
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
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
import kinuvo.protocol.operation.ErrorTypeDescriptor
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.operation.OperationKind
import kinuvo.protocol.operation.PayloadDescriptor
import kinuvo.protocol.operation.Payloads
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.operation.TypeShape
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.IdempotencyKeyHeader
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.testing.RealTime
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

/** A Keyed command any catalog can declare; its only test is this synthetic one, since no catalog command is Keyed yet. */
private val KeyedEcho = OperationDescriptor(
    name = "test.echo",
    kind = OperationKind.Command,
    capabilities = setOf(Capability.Device),
    errors = ErrorTypeDescriptor("test", setOf(WireErrorCode.InvalidParams)),
    since = 1,
    payloads = Payloads.Unary(PayloadDescriptor(TypeShape.Json), PayloadDescriptor(TypeShape.Json)),
    retry = Retry.Keyed,
)

/** Counts how many times its one Keyed command actually ran, echoing its params back as the result. */
private class KeyedRuntime : OperationRuntime {
    var calls = 0
    override val epoch = "e1"
    override val catalog = listOf(KeyedEcho)
    var revoked = false
    override suspend fun capabilities(credential: Credential) = setOf(Capability.Device).takeUnless { revoked }
    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential): Outcome<JsonElement> {
        calls++
        return Outcome.Ok(params)
    }
    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> =
        Outcome.Failed(WireError(WireErrorCode.InvalidParams, "no views"))
    override suspend fun awaitInvalid(credential: Credential) = awaitCancellation()
}

private suspend fun keyedTest(block: suspend (url: String, http: HttpClient, runtime: KeyedRuntime) -> Unit) {
    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
    val runtime = KeyedRuntime()
    val gateway = HttpGateway(runtime, scope, clock = fixedSources().clock)
    val listener = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { httpGateway { gateway } } }.startSuspend()
    val http = HttpClient(ClientCIO)
    try {
        block("http://127.0.0.1:${listener.engine.resolvedConnectors().first().port}", http, runtime)
    } finally {
        http.close()
        scope.cancel()
        listener.stopSuspend(0, 0)
    }
}

val KeyedCommandsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a keyed command without an idempotency key is refused") {
        keyedTest { url, http, runtime ->
            val response = http.post("$url/operations/test.echo") { bearerAuth("token"); setBody("""{"n":1}""") }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(WireErrorCode.InvalidParams, ProtocolJson.decodeFromString(WireError.serializer(), response.bodyAsText()).code)
            assertEquals(0, runtime.calls)
        }
    }

    test("a replay with the same key and body returns the stored outcome without rerunning the command") {
        keyedTest { url, http, runtime ->
            suspend fun post(body: String) = http.post("$url/operations/test.echo") { bearerAuth("token"); header(IdempotencyKeyHeader, "k1"); setBody(body) }
            val first = post("""{"n":1}""")
            val second = post("""{"n":1}""")
            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals(first.bodyAsText(), second.bodyAsText())
            assertEquals(1, runtime.calls)
        }
    }

    test("the same key with a different body is a conflict, and the stored result is untouched") {
        keyedTest { url, http, runtime ->
            suspend fun post(body: String) = http.post("$url/operations/test.echo") { bearerAuth("token"); header(IdempotencyKeyHeader, "k1"); setBody(body) }
            val first = post("""{"n":1}""")
            val conflict = post("""{"n":2}""")
            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals(HttpStatusCode.Conflict, conflict.status)
            assertEquals(WireErrorCode.Conflict, ProtocolJson.decodeFromString(WireError.serializer(), conflict.bodyAsText()).code)
            assertEquals(1, runtime.calls)
            assertEquals(first.bodyAsText(), post("""{"n":1}""").bodyAsText())
            assertEquals(1, runtime.calls)
        }
    }

    test("different idempotency keys run the command again") {
        keyedTest { url, http, runtime ->
            suspend fun post(key: String) = http.post("$url/operations/test.echo") { bearerAuth("token"); header(IdempotencyKeyHeader, key); setBody("""{"n":1}""") }
            post("k1")
            post("k2")
            assertEquals(2, runtime.calls)
        }
    }

    test("a replay is refused once the credential is revoked, even though its outcome is stored") {
        keyedTest { url, http, runtime ->
            suspend fun post() = http.post("$url/operations/test.echo") { bearerAuth("token"); header(IdempotencyKeyHeader, "k1"); setBody("""{"n":1}""") }
            assertEquals(HttpStatusCode.OK, post().status)
            runtime.revoked = true
            val replay = post()
            assertEquals(HttpStatusCode.Unauthorized, replay.status)
            assertEquals(WireErrorCode.Unauthenticated, ProtocolJson.decodeFromString(WireError.serializer(), replay.bodyAsText()).code)
            assertEquals(1, runtime.calls)
        }
    }
}
