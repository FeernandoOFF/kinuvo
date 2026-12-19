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
import io.ktor.server.routing.options
import kinuvo.protocol.runtime.BrowserAuth
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.connection.*
import kinuvo.protocol.runtime.BootstrapRuntime
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.IdempotencyKeyHeader
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.RunAgentInput
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.produceIn
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject

/**
 * How a gateway's event streams behave: each keeps its last [buffer] events to replay a dropped connection, lives [retention]
 * after its connection drops, and sends a comment every [heartbeat] so a dead connection is noticed. Its buffered screen frames
 * and statuses hold at most [screenBytes] UTF-8 bytes. Replacement cleanup waits at most [replacementTimeout] before refusing the opening.
 */
data class StreamLimits(val buffer: Int = 256, val retention: Duration = 60.seconds, val heartbeat: Duration = 15.seconds, val views: Int = StreamEvents.MaxViews,
    val screenBytes: Long = 8L * 1024 * 1024, val replacementTimeout: Duration = 5.seconds) {
    init { require(buffer > 0 && views > 0 && screenBytes > 0 && replacementTimeout.isPositive() && replacementTimeout.isFinite()) }
}

/**
 * The HTTP gateway over [runtime]: `POST /operations/{name}` for queries and commands, and `GET /events`, one SSE stream per SDK
 * instance carrying its views, the event families it asked for, its Session subscriptions and Device calls; `POST /device-calls/{id}`
 * answers a Device call, and `POST /agui/agents/{agent}/sessions/{session}` runs a Session for a stock AG-UI client. It holds no per-operation code; [runtime] authorises every call. Streams run in [scope].
 */
class HttpGateway(
    val runtime: OperationRuntime,
    scope: CoroutineScope,
    limits: StreamLimits = StreamLimits(),
    retries: RetryLimits = RetryLimits(),
    clock: Clock,
    streamIds: () -> String = { Uuid.random().toString() },
) {
    internal val streams = Streams(runtime, scope, limits, streamIds, runtime.limits)
    internal val admission = Admission(runtime.limits)
    internal val streamIds = streamIds
    internal val keyedRetries = KeyedRetries(clock, retries)
    internal val heartbeat = limits.heartbeat
}

/**
 * Mounts [gateway] here. [admit] applies the listener's origin and proxy rules first and refuses a call by returning false. The
 * gateway is read per call, so a host can swap it, as a restart does.
 */
fun Route.httpGateway(admit: suspend ApplicationCall.() -> Boolean = { true },
    resolve: suspend ApplicationCall.() -> Credential? = { bearer() },
    peer: suspend ApplicationCall.() -> String? = { null }, gateway: () -> HttpGateway) {
    for (path in listOf("/auth/device", "/catalog", "/operations/{name}", "/events", "/events/{id}/close", "/device-calls/{id}", "/agui/agents/{agent}/sessions/{session}")) options(path) {
        call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
    }
    post("/auth/device") {
        if (!call.admit()) return@post call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gw = gateway()
        val bootstrap = gw.runtime as? BootstrapRuntime ?: return@post call.fail(WireError(WireErrorCode.NotFound, "Bootstrap unavailable"))
        if (call.request.cookies[BrowserAuth.Cookie] != null) return@post call.fail(Unauthenticated)
        val credential = call.resolve()
        if (call.request.header(HttpHeaders.Authorization) != null && credential == null) return@post call.fail(Unauthenticated)
        if (credential != null && gw.runtime.capabilities(credential) == null) return@post call.fail(Unauthenticated)
        val permit = gw.admission.post(credential, reserved = false) ?: return@post call.fail(Overloaded)
        try {
            var stalled = true
            val bytes = withTimeoutOrNull(gw.runtime.limits.bootstrapReadTimeout) { call.body(gw.runtime.limits.bootstrapBytes).also { stalled = false } }
            if (stalled) return@post call.respondText("Request timeout", status = HttpStatusCode.RequestTimeout)
            bytes ?: return@post
            val params = runCatching { ProtocolJson.decodeFromString(BootstrapParams.serializer(), bytes.decodeToString()) }.getOrNull()
                ?: return@post call.fail(WireError(WireErrorCode.InvalidParams, "Invalid bootstrap request"))
            when (val outcome = bootstrap.bootstrap(params, credential, call.peer())) {
                is Outcome.Ok -> {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondText(ProtocolJson.encodeToString(BootstrapResult.serializer(), outcome.value), ContentType.Application.Json)
                }
                is Outcome.Failed -> call.fail(outcome.error)
            }
        } finally { withContext(NonCancellable) { permit.detach() } }
    }
    get("/catalog") {
        if (!call.admit()) return@get call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gw = gateway()
        val credential = call.resolve() ?: return@get call.fail(Unauthenticated)
        val bootstrap = gw.runtime as? BootstrapRuntime ?: return@get call.fail(WireError(WireErrorCode.NotFound, "Catalog unavailable"))
        val major = call.request.header(CatalogVersion.Header)?.toIntOrNull()
            ?: return@get call.fail(WireError(WireErrorCode.InvalidParams, "Supply the ${CatalogVersion.Header} header"))
        when (val outcome = bootstrap.describe(credential, major)) {
            is Outcome.Ok -> {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondText(ProtocolJson.encodeToString(ConnectionDescription.serializer(), outcome.value), ContentType.Application.Json)
            }
            is Outcome.Failed -> call.fail(outcome.error)
        }
    }
    post("/operations/{name}") {
        if (!call.admit()) return@post call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gw = gateway()
        val runtime = gw.runtime
        val credential = call.resolve()?.takeIf { runtime.capabilities(it) != null } ?: return@post call.fail(Unauthenticated)
        val name = call.parameters["name"].orEmpty()
        val permit = gw.admission.post(credential, name == "voice.cancel") ?: return@post call.fail(Overloaded)
        try {
            val bytes = call.body(runtime.limits.bodyBytes) ?: return@post
            val params = if (bytes.isEmpty()) JsonObject(emptyMap()) else runCatching { ProtocolJson.parseToJsonElement(bytes.decodeToString()) }.getOrNull()
                ?: return@post call.fail(WireError(WireErrorCode.InvalidParams, "The body is not JSON"))
            val descriptor = runtime.catalog.firstOrNull { it.name == name }
            val stream = call.request.header(StreamEvents.StreamHeader)?.trim()?.takeIf { it.isNotEmpty() }
            val request = call.request.header(StreamEvents.RequestHeader)?.trim()?.takeIf { it.isNotEmpty() }
            val outcome = if (descriptor?.retry != Retry.Keyed) runtime.invoke(name, params, credential, stream, request) else {
                // A stored outcome replays only to a caller that is still authorised, so check before consulting the store.
                val granted = runtime.capabilities(credential) ?: return@post call.fail(Unauthenticated)
                if (!descriptor.permits(granted)) return@post call.fail(WireError(WireErrorCode.Forbidden, "$name is not permitted for this credential"))
                val key = call.request.header(IdempotencyKeyHeader)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@post call.fail(WireError(WireErrorCode.InvalidParams, "$name needs an $IdempotencyKeyHeader header"))
                gw.keyedRetries.resolve(credential, name, key, KeyedRetries.fingerprint(bytes)) { runtime.invoke(name, params, credential, stream, request) }
            }
            when (outcome) {
                is Outcome.Ok -> call.respondText(ProtocolJson.encodeToString(outcome.value), ContentType.Application.Json)
                is Outcome.Failed -> call.fail(outcome.error)
            }
        } finally { withContext(NonCancellable) { permit.detach() } }
    }
    post("/device-calls/{id}") {
        if (!call.admit()) return@post call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gw = gateway()
        val runtime = gw.runtime
        val credential = call.resolve()?.takeIf { runtime.capabilities(it) != null } ?: return@post call.fail(Unauthenticated)
        val permit = gw.admission.post(credential, reserved = true) ?: return@post call.fail(Overloaded)
        try {
            val bytes = call.body(runtime.limits.bodyBytes) ?: return@post
            val answer = runCatching { ProtocolJson.decodeFromString(DeviceCallAnswer.serializer(), bytes.decodeToString()) }.getOrNull()
                ?: return@post call.fail(WireError(WireErrorCode.InvalidParams, "Invalid Device call answer"))
            val stream = call.request.header(StreamEvents.StreamHeader)?.trim()?.takeIf { it.isNotEmpty() }
            when (val outcome = runtime.answer(call.parameters["id"].orEmpty(), answer, credential, stream)) {
                is Outcome.Ok -> call.respondText("{}", ContentType.Application.Json)
                is Outcome.Failed -> call.fail(outcome.error)
            }
        } finally { withContext(NonCancellable) { permit.detach() } }
    }
    post("/agui/agents/{agent}/sessions/{session}") {
        if (!call.admit()) return@post call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gw = gateway()
        val credential = call.bearer()?.takeIf { gw.runtime.capabilities(it) != null } ?: return@post call.fail(Unauthenticated)
        val permit = gw.admission.post(credential, reserved = false) ?: return@post call.fail(Overloaded)
        try {
            val bytes = call.body(gw.runtime.limits.bodyBytes) ?: return@post
            val input = runCatching { ProtocolJson.decodeFromString(RunAgentInput.serializer(), bytes.decodeToString()) }.getOrNull()
                ?: return@post call.fail(WireError(WireErrorCode.InvalidParams, "Invalid RunAgentInput"))
            val session = SessionId(call.parameters["session"].orEmpty())
            if (input.threadId != session.value) return@post call.fail(WireError(WireErrorCode.InvalidParams, "The thread id must be the route's Session"))
            val run = AgUiRun(gw.runtime, credential, AgentId(call.parameters["agent"].orEmpty()), session, "agui:${gw.streamIds()}", input)
            val streamPermit = gw.admission.stream(credential) ?: return@post call.fail(Overloaded)
            try {
                coroutineScope {
                    val invalid = async(start = CoroutineStart.UNDISPATCHED) { gw.runtime.awaitInvalid(credential) }
                    val opened = gw.runtime.events(emptySet(), credential, run.stream) as? Outcome.Ok ?: run { invalid.cancel(); return@coroutineScope call.fail(Unauthenticated) }
                    val updates = opened.value.mapNotNull { sessionUpdate(it.name, it.payload, session) }.produceIn(this)
                    val attachment = gw.runtime.attach(credential, run.stream)
                    try {
                        val plan = run.start(updates).getOrElse {
                            return@coroutineScope call.fail((it as? AgUiRefusal)?.error ?: WireError(WireErrorCode.Internal, "The run failed to start"))
                        }
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        // Leaving early only stops this stream; the run goes on, as runs do when a client disconnects.
                        call.respondBytesWriter(ContentType.Text.EventStream) { run.write(plan, updates, this, gw.heartbeat, invalid) }
                    } finally {
                        withContext(NonCancellable) { attachment.detach() }
                        updates.cancel()
                        invalid.cancel()
                    }
                }
            } finally { withContext(NonCancellable) { streamPermit.detach() } }
        } finally { withContext(NonCancellable) { permit.detach() } }
    }
    post("/events/{id}/close") {
        if (!call.admit()) return@post call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gw = gateway()
        val credential = call.resolve()?.takeIf { gw.runtime.capabilities(it) != null } ?: return@post call.fail(Unauthenticated)
        val permit = gw.admission.post(credential, reserved = false) ?: return@post call.fail(Overloaded)
        try {
            if (!gw.streams.close(credential, call.parameters["id"].orEmpty()))
                return@post call.fail(WireError(WireErrorCode.NotFound, "No event stream"))
            call.respondText("", status = HttpStatusCode.NoContent)
        } finally { withContext(NonCancellable) { permit.detach() } }
    }
    get("/events") {
        if (!call.admit()) return@get call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        val gateway = gateway()
        val credential = call.resolve()?.takeIf { gateway.runtime.capabilities(it) != null } ?: return@get call.fail(Unauthenticated)
        val views = call.request.queryParameters[StreamEvents.ViewsParameter]?.let {
            runCatching { ProtocolJson.decodeFromString(ListSerializer(ViewRequest.serializer()), it) }.getOrNull()
                ?: return@get call.fail(WireError(WireErrorCode.InvalidParams, "Invalid views"))
        }.orEmpty()
        if (views.size > gateway.streams.limits.views || views.map { it.id }.toSet().size != views.size) return@get call.fail(WireError(WireErrorCode.InvalidParams, "Invalid views"))
        val events = call.request.queryParameters[StreamEvents.EventsParameter]?.let {
            runCatching { ProtocolJson.decodeFromString(SetSerializer(String.serializer()), it) }.getOrNull()?.takeIf { names -> names.size <= MAX_EVENTS }
                ?: return@get call.fail(WireError(WireErrorCode.InvalidParams, "Invalid events"))
        }.orEmpty()
        val permit = gateway.admission.stream(credential) ?: return@get call.fail(Overloaded)
        try {
            val connection = try {
                gateway.streams.attach(credential, views, StreamPosition.parse(call.request.header(HttpHeaders.LastEventID)), events, call.request.header(StreamEvents.ReplaceHeader))
            } catch (_: AttachedStream) {
                return@get call.fail(WireError(WireErrorCode.Conflict, "The predecessor is still attached"))
            }
                ?: return@get call.fail(if (gateway.runtime.capabilities(credential) == null) Unauthenticated else Overloaded)
            try {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondBytesWriter(ContentType.Text.EventStream) {
                    try { connection.write(this, gateway.runtime.epoch, gateway.heartbeat) } finally { gateway.streams.detach(connection) }
                }
            } finally {
                // The writer may never run, e.g. when the client leaves first; detaching twice is harmless.
                withContext(NonCancellable) { gateway.streams.detach(connection) }
            }
        } finally { withContext(NonCancellable) { permit.detach() } }
    }
}

private suspend fun ApplicationCall.body(limit: Long): ByteArray? {
    val bytes = receiveChannel().readBuffer(limit + 1).readByteArray()
    if (bytes.size <= limit) return bytes
    fail(WireError(WireErrorCode.InvalidParams, "The request is too large"))
    return null
}

/**
 * Writes this connection to [out] until it ends: the opening, the replay, then live events with a comment every [heartbeat]. Once it
 * ends nothing more is written; a credential that went invalid gets a [StreamEvents.Closed] event. A client that doesn't take the
 * last writes within [STOP_GRACE] has its response aborted instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun Connection.write(out: ByteWriteChannel, epoch: String, heartbeat: Duration) = coroutineScope {
    val writing = Mutex()
    suspend fun event(event: String, data: String, id: StreamPosition?): Boolean {
        if (ended.isCompleted || !stream.authorize()) return false
        return writing.withLock {
            if (ended.isCompleted) return false
            out.send(event, data, id)
            true
        }
    }
    val writer = launch {
        if (!event(StreamEvents.Opened, ProtocolJson.encodeToString(StreamOpened.serializer(), StreamOpened(stream.id, epoch, resumed)), null)) return@launch
        for (sent in replay) if (!event(sent.event, sent.data, StreamPosition(stream.id, sent.sequence))) return@launch
        while (true) {
            val next = select<ChannelResult<Sent>?> {
                live.onReceiveCatching { it }
                onTimeout(heartbeat) { null }
            }
            if (next == null) {
                if (!event("", "", null)) return@launch
                continue
            }
            val sent = next.getOrNull() ?: return@launch
            if (!event(sent.event, sent.data, StreamPosition(stream.id, sent.sequence))) return@launch
        }
    }
    select { writer.onJoin {}; ended.onAwait {} }
    val stopped = withTimeoutOrNull(STOP_GRACE) {
        writing.lock()
        writer.cancelAndJoin()
        ended.takeIf { it.isCompleted }?.await()?.let { out.send(StreamEvents.Closed, it, null) }
        true
    } ?: false
    if (!stopped) {
        writer.cancelAndJoin()
        out.cancel(CancellationException("The client stopped reading"))
    }
}

private suspend fun ByteWriteChannel.send(event: String, data: String, id: StreamPosition?) {
    writeStringUtf8(if (event.isEmpty()) ":\n\n" else buildString {
        if (id != null) append("id: ").append(id).append('\n')
        append("event: ").append(event).append('\n')
        data.lineSequence().forEach { append("data: ").append(it).append('\n') }
        append('\n')
    })
    flush()
}

/** Mirrors the route table's requirement: all declared capabilities, or a Device or Link when none are declared. */
private fun OperationDescriptor.permits(granted: Set<Capability>) =
    if (capabilities.isEmpty()) Capability.Device in granted || Capability.Link in granted else granted.containsAll(capabilities)

private fun ApplicationCall.bearer(): Credential? =
    request.header(HttpHeaders.Authorization)?.takeIf { request.cookies[BrowserAuth.Cookie] == null }?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()?.takeIf { it.isNotEmpty() }?.let(::Credential)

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

internal val Unauthenticated = WireError(WireErrorCode.Unauthenticated, "Invalid or expired credential")
private const val MAX_EVENTS = 64
private val Overloaded = WireError(WireErrorCode.Unavailable, "The gateway is at capacity")
private val STOP_GRACE = 1.seconds
