package kinuvo.client

import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewFailed
import kinuvo.protocol.runtime.ViewRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer

/** A view the transport keeps: its latest [state] (null until the first snapshot), or the [error] that kept it from opening. */
class WatchedView<S> internal constructor() {
    internal val current = MutableStateFlow<S?>(null)
    internal val failure = MutableStateFlow<WireError?>(null)
    internal val resetCount = MutableStateFlow(0)
    val state: StateFlow<S?> = current
    val error: StateFlow<WireError?> = failure
    /** How many snapshots replaced the view after its first: resets after a gap, a lost stream or a Server restart. */
    val resets: StateFlow<Int> = resetCount
}

/** Why a [HttpTransport.connect] returned. */
sealed interface StreamEnd {
    /** The connection dropped; connecting again resumes the stream if the Server still buffers what was missed. */
    data object Dropped : StreamEnd
    /** A delta didn't apply on its view's revision; connecting again starts a new stream and every view resets. */
    data object Gap : StreamEnd
    /** The Server ended the stream for good, e.g. because the credential was revoked or rotated. */
    data class Closed(val error: WireError) : StreamEnd
}

/**
 * The HTTP gateway transport (ADR 0053): [call] posts a query or command; [watch] keeps a view current over the instance's one
 * event stream, which [connect] runs. It applies a delta only on the revision it names and starts over on a gap or an epoch change.
 */
class HttpTransport(private val baseUrl: String, private val token: String, http: HttpClient) {
    private val http = http.config { install(SSE) }
    private val lock = Mutex()
    private val views = LinkedHashMap<String, Watch<*, *, *>>()
    private var position: StreamPosition? = null
    /** The latest stream opening: its id, the Server's epoch and whether it resumed. */
    val stream: StateFlow<StreamOpened?> field = MutableStateFlow(null)

    suspend fun <P, R> call(method: RequestType<P, R>, params: P): R {
        val response = http.post("${baseUrl.removeSuffix("/")}/operations/${method.name}") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(ProtocolJson.encodeToString(method.params, params))
        }
        val text = response.bodyAsText()
        if (response.status == HttpStatusCode.OK) return ProtocolJson.decodeFromString(method.result, text)
        throw (runCatching { ProtocolJson.decodeFromString(WireError.serializer(), text) }.getOrNull()
            ?: WireError(WireErrorCode.Internal, "HTTP ${response.status.value}")).toException()
    }

    /** Keeps [view] for [params] current from the next [connect] on; [apply] folds a delta into the state. */
    suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S): WatchedView<S> = lock.withLock {
        val id = "v${views.size + 1}"
        val watch = Watch(ViewRequest(id, view.name, ProtocolJson.encodeToJsonElement(view.params, params)), view, apply)
        views[id] = watch
        watch.watched
    }

    /** Runs one connection of the event stream until it ends, resuming the last one when the Server still can. */
    suspend fun connect(): StreamEnd {
        val (requests, last) = lock.withLock { views.values.map { it.request } to position }
        var end: StreamEnd = StreamEnd.Dropped
        try {
            http.sse("${baseUrl.removeSuffix("/")}/events", request = {
                header(HttpHeaders.Authorization, "Bearer $token")
                last?.let { header(HttpHeaders.LastEventID, it.toString()) }
                parameter(StreamEvents.ViewsParameter, ProtocolJson.encodeToString(ListSerializer(ViewRequest.serializer()), requests))
            }) {
                incoming.collect { event ->
                    val data = event.data.orEmpty()
                    when (event.event) {
                        StreamEvents.Opened -> stream.value = ProtocolJson.decodeFromString(StreamOpened.serializer(), data)
                        StreamEvents.Snapshot, StreamEvents.Delta -> {
                            val update = ProtocolJson.decodeFromString(ViewEvent.serializer(), data)
                            val applied = lock.withLock { views[update.view]?.receive(update) ?: true }
                            if (!applied) {
                                lock.withLock { position = null }
                                throw GapException()
                            }
                        }
                        StreamEvents.ViewFailed -> ProtocolJson.decodeFromString(ViewFailed.serializer(), data).let { failed ->
                            lock.withLock { views[failed.view]?.fail(failed.error) }
                        }
                        StreamEvents.Closed -> end = StreamEnd.Closed(ProtocolJson.decodeFromString(WireError.serializer(), data))
                    }
                    StreamPosition.parse(event.id)?.let { lock.withLock { position = it } }
                }
            }
        } catch (_: GapException) {
            return StreamEnd.Gap
        } catch (e: CancellationException) {
            throw e
        } catch (e: SSEClientException) {
            if (generateSequence<Throwable>(e) { it.cause }.any { it is GapException }) return StreamEnd.Gap
            val status = e.response?.status ?: return StreamEnd.Dropped
            val error = runCatching { ProtocolJson.decodeFromString(WireError.serializer(), e.response!!.bodyAsText()) }.getOrNull()
            return if (status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden) StreamEnd.Closed(error ?: WireError(WireErrorCode.Unauthenticated, "HTTP ${status.value}"))
            else StreamEnd.Dropped
        }
        return end
    }

    private class GapException : Exception()

    private class Watch<P, S, D>(val request: ViewRequest, private val view: View<P, S, D, *>, private val apply: (S, D) -> S) {
        val watched = WatchedView<S>()
        private var epoch: String? = null
        private var revision = -1L

        /** Applies [event]; false when a delta doesn't sit on this view's revision and epoch. */
        fun receive(event: ViewEvent): Boolean {
            val base = event.base
            if (base == null) {
                if (epoch != null) watched.resetCount.value++
                epoch = event.epoch
                revision = event.revision
                watched.current.value = ProtocolJson.decodeFromJsonElement(view.snapshot, event.payload)
                watched.failure.value = null
                return true
            }
            val current = watched.current.value
            if (event.epoch != epoch || base != revision || current == null) return false
            revision = event.revision
            watched.current.value = apply(current, ProtocolJson.decodeFromJsonElement(view.delta, event.payload))
            return true
        }

        fun fail(error: WireError) { watched.failure.value = error }
    }
}
