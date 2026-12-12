package kinuvo.gateways.http

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewFailed
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.runtime.ViewUpdate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One event of a stream, at its transport [sequence]. */
internal class Sent(val sequence: Long, val event: String, val data: String)

/** A connection on [stream]: what it replays after [resumed], then the live events, until [ended]. */
internal class Connection(val stream: Stream, val resumed: Boolean, val replay: List<Sent>, val live: Channel<Sent>) {
    /** Completes when the connection must stop: with the [StreamEvents.Closed] data when its credential went invalid, otherwise null. */
    val ended = CompletableDeferred<String?>()

    /** Stops the connection and discards what it hasn't sent. */
    fun end(reason: String?) {
        ended.complete(reason)
        live.cancel()
    }
}

/**
 * One SDK instance's event stream. Its views run whether or not a connection is attached, so a dropped connection replays from
 * [StreamLimits.buffer] events; one that fell further behind starts a new stream, and every view resets with a snapshot.
 */
internal class Stream(val id: String, val credential: Credential, private val runtime: OperationRuntime, parent: CoroutineScope, private val limits: StreamLimits, private val ended: (Stream) -> Unit) {
    private val lock = Mutex()
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val buffer = ArrayDeque<Sent>()
    private val views = HashMap<String, Pair<ViewRequest, Job>>()
    private var current: Connection? = null
    private var expiry: Job? = null
    private var closed = false
    /** The last transport sequence; tests wait on it. */
    val sequence: StateFlow<Long> field = MutableStateFlow(0L)

    init {
        scope.launch {
            runtime.awaitInvalid(credential)
            close(ProtocolJson.encodeToString(WireError.serializer(), Unauthenticated))
        }
    }

    /** Attaches a connection that last saw [last], or a fresh one when null; null when the buffer no longer covers [last]. */
    suspend fun connect(requests: List<ViewRequest>, last: Long?): Connection? = lock.withLock {
        if (closed || last != null && (last > sequence.value || last < sequence.value - buffer.size)) return null
        expiry?.cancel()
        current?.end(null)
        val replay = if (last != null) buffer.filter { it.sequence > last } else emptyList()
        views.keys.filter { id -> requests.none { it.id == id } }.forEach { views.remove(it)?.second?.cancel() }
        requests.filter { views[it.id]?.first != it }.forEach { request ->
            views.remove(request.id)?.second?.cancel()
            views[request.id] = request to scope.launch { serve(request) }
        }
        Connection(this, last != null, replay, Channel(limits.buffer)).also { current = it }
    }

    suspend fun disconnect(connection: Connection) = lock.withLock {
        connection.end(null)
        if (current === connection && !closed) detach()
    }

    /** Leaves the stream without a connection, ending it once [StreamLimits.retention] passes. */
    private fun detach() {
        current = null
        expiry = scope.launch { delay(limits.retention); close(null) }
    }

    private suspend fun serve(request: ViewRequest) {
        try {
            when (val opened = runtime.open(request.operation, request.params, credential)) {
                is Outcome.Failed -> failed(request, opened.error)
                is Outcome.Ok -> opened.value.collect { update ->
                    val (event, base) = when (update) {
                        is ViewUpdate.Snapshot -> StreamEvents.Snapshot to null
                        is ViewUpdate.Delta -> StreamEvents.Delta to update.base
                    }
                    val payload = when (update) {
                        is ViewUpdate.Snapshot -> update.payload
                        is ViewUpdate.Delta -> update.payload
                    }
                    append(event, ProtocolJson.encodeToString(ViewEvent.serializer(), ViewEvent(request.id, runtime.epoch, update.revision, base, payload)))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(request, WireError(WireErrorCode.Internal, "The view failed"))
        }
    }

    private suspend fun failed(request: ViewRequest, error: WireError) =
        append(StreamEvents.ViewFailed, ProtocolJson.encodeToString(ViewFailed.serializer(), ViewFailed(request.id, error)))

    private suspend fun append(event: String, data: String) = lock.withLock {
        if (closed) return@withLock
        val sent = Sent(sequence.value + 1, event, data)
        buffer.addLast(sent)
        while (buffer.size > limits.buffer) buffer.removeFirst()
        sequence.value = sent.sequence
        val connection = current ?: return@withLock
        if (connection.live.trySend(sent).isFailure) {
            connection.end(null)
            detach()
        }
    }

    /** Ends the stream, telling an attached connection why with a [StreamEvents.Closed] event when [reason] is set. */
    suspend fun close(reason: String?) {
        lock.withLock {
            if (closed) return
            closed = true
            expiry?.cancel()
            current?.end(reason)
            current = null
        }
        ended(this)
        scope.cancel()
    }
}

/** The gateway's streams by id. */
internal class Streams(private val runtime: OperationRuntime, private val scope: CoroutineScope, val limits: StreamLimits, private val ids: () -> String) {
    private val streams = ConcurrentHashMap<String, Stream>()

    operator fun get(id: String): Stream? = streams[id]

    /** Resumes the stream [position] names when it belongs to [credential] and its buffer covers the gap; otherwise opens a new one. */
    suspend fun attach(credential: Credential, views: List<ViewRequest>, position: StreamPosition?): Connection {
        if (position != null) streams[position.stream]?.takeIf { it.credential == credential }?.let { existing ->
            existing.connect(views, position.sequence)?.let { return it }
            existing.close(null)
        }
        val stream = Stream(ids(), credential, runtime, scope, limits) { streams.remove(it.id) }.also { streams[it.id] = it }
        return requireNotNull(stream.connect(views, last = null))
    }

    suspend fun detach(connection: Connection) = connection.stream.disconnect(connection)
}
