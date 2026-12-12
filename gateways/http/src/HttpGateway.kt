package kinuvo.gateways.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewRequest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject

/**
 * How a gateway's event streams behave: each keeps its last [buffer] events to replay a dropped connection, lives [retention]
 * after its connection drops, and sends a comment every [heartbeat] so a dead connection is noticed.
 */
data class StreamLimits(val buffer: Int = 256, val retention: Duration = 60.seconds, val heartbeat: Duration = 15.seconds, val views: Int = 32) {
    init { require(buffer > 0 && views > 0) }
}

/**
 * The HTTP gateway over [runtime]: `POST /operations/{name}` for queries and commands, and `GET /events`, one SSE stream per SDK
 * instance carrying its views. It holds no per-operation code; [runtime] authorises every call. Streams run in [scope].
 */
class HttpGateway(
    val runtime: OperationRuntime,
    scope: CoroutineScope,
    limits: StreamLimits = StreamLimits(),
    streamIds: () -> String = { Uuid.random().toString() },
) {
    internal val streams = Streams(runtime, scope, limits, streamIds)
    internal val heartbeat = limits.heartbeat
}

/**
 * Mounts [gateway] here. [admit] applies the listener's origin and proxy rules first and refuses a call by returning false. The
 * gateway is read per call, so a host can swap it, as a restart does.
 */
fun Route.httpGateway(admit: suspend ApplicationCall.() -> Boolean = { true }, gateway: () -> HttpGateway) {
    post("/operations/{name}") {
        if (!call.admit()) return@post call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val runtime = gateway().runtime
        val credential = call.bearer() ?: return@post call.fail(Unauthenticated)
        val name = call.parameters["name"].orEmpty()
        val bytes = call.receiveChannel().readBuffer(MAX_BODY + 1).readByteArray()
        if (bytes.size > MAX_BODY) return@post call.fail(WireError(WireErrorCode.InvalidParams, "The request is too large"))
        val params = if (bytes.isEmpty()) JsonObject(emptyMap()) else runCatching { ProtocolJson.parseToJsonElement(bytes.decodeToString()) }.getOrNull()
            ?: return@post call.fail(WireError(WireErrorCode.InvalidParams, "The body is not JSON"))
        when (val outcome = runtime.invoke(name, params, credential)) {
            is Outcome.Ok -> call.respondText(ProtocolJson.encodeToString(outcome.value), ContentType.Application.Json)
            is Outcome.Failed -> call.fail(outcome.error)
        }
    }
    get("/events") {
        if (!call.admit()) return@get call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gateway = gateway()
        val credential = call.bearer()?.takeIf { gateway.runtime.capabilities(it) != null } ?: return@get call.fail(Unauthenticated)
        val views = call.request.queryParameters[StreamEvents.ViewsParameter]?.let {
            runCatching { ProtocolJson.decodeFromString(ListSerializer(ViewRequest.serializer()), it) }.getOrNull()
                ?: return@get call.fail(WireError(WireErrorCode.InvalidParams, "Invalid views"))
        }.orEmpty()
        if (views.size > gateway.streams.limits.views || views.map { it.id }.toSet().size != views.size) return@get call.fail(WireError(WireErrorCode.InvalidParams, "Invalid views"))
        val connection = gateway.streams.attach(credential, views, StreamPosition.parse(call.request.header(HttpHeaders.LastEventID)))
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondBytesWriter(ContentType.Text.EventStream) {
            try {
                send(StreamEvents.Opened, ProtocolJson.encodeToString(StreamOpened.serializer(), StreamOpened(connection.stream.id, gateway.runtime.epoch, connection.resumed)), null)
                connection.replay.forEach { send(it.event, it.data, StreamPosition(connection.stream.id, it.sequence)) }
                while (true) {
                    val next = withTimeoutOrNull(gateway.heartbeat) { connection.live.receiveCatching() }
                    if (next == null) { writeStringUtf8(":\n\n"); flush(); continue }
                    val sent = next.getOrNull() ?: break
                    send(sent.event, sent.data, StreamPosition(connection.stream.id, sent.sequence))
                }
            } finally {
                gateway.streams.detach(connection)
            }
        }
    }
}

private suspend fun ByteWriteChannel.send(event: String, data: String, id: StreamPosition?) {
    writeStringUtf8(buildString {
        if (id != null) append("id: ").append(id).append('\n')
        append("event: ").append(event).append('\n')
        data.lineSequence().forEach { append("data: ").append(it).append('\n') }
        append('\n')
    })
    flush()
}

private fun ApplicationCall.bearer(): Credential? =
    request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()?.takeIf { it.isNotEmpty() }?.let(::Credential)

private suspend fun ApplicationCall.fail(error: WireError) =
    respondText(ProtocolJson.encodeToString(WireError.serializer(), error), ContentType.Application.Json, status(error.code))

/** The HTTP status of a [WireError] code; a code this gateway doesn't know is a server failure. */
fun status(code: String): HttpStatusCode = when (code) {
    WireErrorCode.InvalidParams -> HttpStatusCode.BadRequest
    WireErrorCode.Unauthenticated -> HttpStatusCode.Unauthorized
    WireErrorCode.Forbidden -> HttpStatusCode.Forbidden
    WireErrorCode.NotFound -> HttpStatusCode.NotFound
    WireErrorCode.Conflict, WireErrorCode.ProtocolMismatch -> HttpStatusCode.Conflict
    WireErrorCode.Unavailable -> HttpStatusCode.ServiceUnavailable
    else -> HttpStatusCode.InternalServerError
}

internal val Unauthenticated = WireError(WireErrorCode.Unauthenticated, "Invalid or expired Device credential")
private const val MAX_BODY = 15L * 1024 * 1024
