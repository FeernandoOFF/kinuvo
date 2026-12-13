// Real loopback sockets: Ktor's test engine hands its client a response only once the response completes.
@file:RealTime

package kinuvo.gateways.http

import kinuvo.testing.fixedSources
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.parameter
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewFailed
import kinuvo.protocol.runtime.ViewRequest
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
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
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.operation.OperationKind
import kinuvo.protocol.operation.Payloads
import kinuvo.protocol.operation.TypeDefinition
import kinuvo.protocol.operation.TypeShape
import kinuvo.testing.RealTime
import kinuvo.testing.server.TestServer
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Operations that end the caller's own credential, so the sweep runs them last. */
private val EndsCredential = setOf("device.rotateToken")

/** Operations a stateless gateway call can't serve yet, each with why (ADR 0053 step 4 lists them); the sweep skips them. */
private val NotServedYet: Map<String, String> = buildMap {
    val screens = "Screen watch, acknowledgement and control state is bound to one connection; a stateless call has none"
    listOf("screens.open", "screens.list", "screens.watch", "screens.unwatch", "screens.ack", "screens.control", "screens.input", "screens.command").forEach { put(it, screens) }
    val voice = "Live calls and ordered voice requests are bound to one connection; a stateless call has none"
    listOf("voice.call.start", "voice.call.peer", "voice.call.pause", "voice.call.resume", "voice.call.end").forEach { put(it, voice) }
    put("voice.cancel", "It answers from ServerRuntime, cancelling a job tracked on one WebSocket connection, and never reaches the route table")
}

/** The smallest JSON [shape] accepts: required fields only, the first case of an enum or union, empty collections. */
private fun minimal(shape: TypeShape, definitions: Map<String, TypeDefinition>, depth: Int = 0): JsonElement = when (shape) {
    TypeShape.Text -> JsonPrimitive("x")
    TypeShape.Flag -> JsonPrimitive(false)
    TypeShape.Integer, TypeShape.Decimal -> JsonPrimitive(0)
    TypeShape.Json -> JsonObject(emptyMap())
    is TypeShape.ListOf -> JsonArray(emptyList())
    is TypeShape.MapOf -> JsonObject(emptyMap())
    is TypeShape.Nullable -> JsonNull
    is TypeShape.Ref -> when (val definition = definitions[shape.name]) {
        is TypeDefinition.Enumeration -> JsonPrimitive(definition.values.first())
        is TypeDefinition.Object -> if (depth > 6) JsonObject(emptyMap()) else JsonObject(definition.fields.filterNot { it.optional }.associate { it.name to minimal(it.shape, definitions, depth + 1) })
        is TypeDefinition.Union -> definition.variants.firstOrNull()?.let { variant ->
            val body = minimal(variant.shape, definitions, depth + 1) as? JsonObject ?: JsonObject(emptyMap())
            JsonObject(mapOf("type" to JsonPrimitive(variant.tag)) + body)
        } ?: JsonObject(emptyMap())
        null -> JsonObject(emptyMap())
    }
}

val CatalogReachabilityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("every catalog view opens on the event stream, and Management is enforced") {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        val server = TestServer.start()
        val gateway = HttpGateway(server.runtime.operations, scope, clock = fixedSources().clock)
        val listener = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { httpGateway { gateway } } }.startSuspend()
        val http = HttpClient(ClientCIO) { install(SSE) }
        try {
            val url = "http://127.0.0.1:${listener.engine.resolvedConnectors().first().port}"
            val management = server.pairDevice("manager")
            val device = server.pairDevice("phone")
            val views = Catalog.operations.map { it.descriptor }.filter { it.kind == OperationKind.View }
            assertTrue(views.isNotEmpty())

            /** Each view's first answer on one stream: null for a snapshot, otherwise the error it failed with. */
            suspend fun open(token: String): Map<String, WireError?> {
                val requests = views.map { view ->
                    val params = (view.payloads as Payloads.View).params
                    ViewRequest(view.name, view.name, minimal(params.root, params.definitions, 0))
                }
                val answers = HashMap<String, WireError?>()
                withTimeout(10.seconds) {
                    http.sse("$url/events", request = {
                        bearerAuth(token)
                        parameter(StreamEvents.ViewsParameter, ProtocolJson.encodeToString(ListSerializer(ViewRequest.serializer()), requests))
                    }) {
                        incoming.first { event ->
                            val data = event.data.orEmpty()
                            when (event.event) {
                                StreamEvents.Snapshot -> answers.getOrPut(ProtocolJson.decodeFromString(ViewEvent.serializer(), data).view) { null }
                                StreamEvents.ViewFailed -> ProtocolJson.decodeFromString(ViewFailed.serializer(), data).let { answers.getOrPut(it.view) { it.error } }
                            }
                            answers.size == views.size
                        }
                    }
                }
                return answers
            }

            val opened = open(management)
            val failed = views.mapNotNull { view ->
                val error = opened[view.name]
                "${view.name}: $error".takeUnless { error == null || error.code == WireErrorCode.InvalidParams || error.code in view.errors.codes }
            }
            assertTrue(failed.isEmpty(), "Views that don't open on the stream:\n" + failed.joinToString("\n"))
            val refused = open(device)
            views.filter { Capability.Management in it.capabilities }.forEach { view ->
                assertTrue(refused[view.name]?.code == WireErrorCode.Forbidden, "${view.name} needs Management, but a Device-only caller got ${refused[view.name]}")
            }
        } finally {
            http.close()
            scope.cancel()
            listener.stopSuspend(0, 0)
            server.stop()
        }
    }

    test("every catalog query and command is reachable through the gateway, and Management is enforced") {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        val server = TestServer.start()
        val gateway = HttpGateway(server.runtime.operations, scope, clock = fixedSources().clock)
        val listener = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { httpGateway { gateway } } }.startSuspend()
        val http = HttpClient(ClientCIO)
        try {
            val url = "http://127.0.0.1:${listener.engine.resolvedConnectors().first().port}"
            // The first pairing on a fresh Server is the Owner (Management); the second is a plain Device (ADR 0052).
            val management = server.pairDevice("manager")
            val device = server.pairDevice("phone")

            suspend fun ask(operation: OperationDescriptor, token: String): WireError? {
                val params = (operation.payloads as Payloads.Unary).params
                val response = http.post("$url/operations/${operation.name}") { bearerAuth(token); setBody(ProtocolJson.encodeToString(minimal(params.root, params.definitions, 0))) }
                return if (response.status == HttpStatusCode.OK) null else ProtocolJson.decodeFromString(WireError.serializer(), response.bodyAsText())
            }

            // A Device without Management hears "Unknown method" for anything outside its reach (ADR 0051's refusal rule),
            // so only operations a Management or Device credential can legitimately name are swept here; the lone
            // Link-only operation (execution.remote.call) is exercised with a Link credential in WireErrorsTest instead.
            assertTrue(NotServedYet.keys.all { name -> Catalog.operations.any { it.name == name } }, "NotServedYet names an operation the catalog lacks")
            val requests = Catalog.operations.map { it.descriptor }.filter { it.kind == OperationKind.Query || it.kind == OperationKind.Command }
                .filter { it.name !in NotServedYet }
                .filter { it.capabilities.isEmpty() || Capability.Device in it.capabilities || Capability.Management in it.capabilities }
                .sortedBy { it.name in EndsCredential }
            assertTrue(requests.isNotEmpty())

            // Reachable is a result, a typed error the operation declares, or params its validation refuses; never an
            // `internal` failure, which is how an operation the gateway can't serve yet surfaces.
            val unreachable = requests.mapNotNull { operation ->
                val error = ask(operation, management)
                val reachable = error == null || (error.message != "Unknown method ${operation.name}" && (error.code == WireErrorCode.InvalidParams || error.code in operation.errors.codes))
                "${operation.name}: $error".takeUnless { reachable }
            }
            assertTrue(unreachable.isEmpty(), "Not reachable through the gateway:\n" + unreachable.joinToString("\n"))

            requests.filter { Capability.Management in it.capabilities }.forEach { operation ->
                val refused = ask(operation, device)
                assertTrue(refused?.code == WireErrorCode.Forbidden, "${operation.name} needs Management, but a Device-only caller got $refused")
            }
        } finally {
            http.close()
            scope.cancel()
            listener.stopSuspend(0, 0)
            server.stop()
        }
    }
}
