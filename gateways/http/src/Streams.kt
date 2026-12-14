package kinuvo.gateways.http

import kinuvo.protocol.Api
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.GatewayLimits
import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewFailed
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.runtime.ViewUpdate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** One event of a stream, at its transport [sequence]. */
internal class Sent(val sequence: Long, val event: String, val data: String, val supersedes: String? = null) {
    val screenBytes = if (supersedes != null) data.encodeToByteArray().size.toLong() else 0L
}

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
internal class Stream(val id: String, val credential: Credential, val events: Set<String>, private val runtime: OperationRuntime, private val parent: CoroutineScope, private val limits: StreamLimits, private val ended: (Stream) -> Unit) {
    private val lock = Mutex()
    private var attachment: Attachment? = null
    private var listening = false
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val buffer = ArrayDeque<Sent>()
    /** What the buffered screen events hold, bounded by [StreamLimits.screenBytes]. */
    private var screenBytes = 0L
    /** The last buffered event dropped for space; a connection that hadn't seen it can't resume. */
    private var evicted = 0L
    private val views = HashMap<String, Pair<ViewRequest, Job>>()
    private var current: Connection? = null
    private var expiry: Job? = null
    private var closed = false
    private var released: Job? = null
    /** The last transport sequence; tests wait on it. */
    val sequence: StateFlow<Long> field = MutableStateFlow(0L)

    fun start() {
        scope.launch {
            runtime.awaitInvalid(credential)
            close(ProtocolJson.encodeToString(WireError.serializer(), Unauthenticated))
        }
    }

    /** Attaches a connection that last saw [last], or a fresh one when null; null when the buffer no longer covers [last]. */
    suspend fun connect(requests: List<ViewRequest>, last: Long?): Connection? = lock.withLock {
        if (closed || last != null && (last > sequence.value || last < evicted)) return null
        expiry?.cancel()
        current?.end(null)
        try {
            if (!listening) {
                // Opened before the connection writes its opening, so the client misses nothing after it.
                val opened = runtime.events(events, credential, id)
                listening = true
                scope.launch { serveEvents(opened) }
            }
            if (attachment == null) attachment = runtime.attach(credential, id)
        } catch (e: Throwable) {
            // Left without a connection, the stream expires like a dropped one.
            detach()
            throw e
        }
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
        release()
        expiry = scope.launch { delay(limits.retention); close(null) }
    }

    /** Ends presence's Connected signal for this stream; it runs in [parent], which outlives the stream. */
    private fun release() {
        val held = attachment ?: return
        attachment = null
        released = parent.launch { held.detach() }
    }

    /** Whether no connection is attached and the stream is still waiting out its retention. */
    suspend fun isDetached(): Boolean = lock.withLock { !closed && current == null }

    /** Closes a detached stream and returns once its views, watches, control and voice requests are cleaned up. */
    suspend fun retire() {
        if (!isDetached()) return
        close(null)
        withContext(NonCancellable) {
            scope.coroutineContext[Job]?.join()
            released?.join()
        }
    }

    /**
     * Sends the event families the stream asked for. When the Server's flow fails, its holder fell behind, so the stream closes:
     * the client's next connection starts a new stream and knows it missed events.
     */
    private suspend fun serveEvents(opened: Outcome<Flow<ServerEvent>>) {
        try {
            (opened as? Outcome.Ok)?.value?.collect {
                when (it.name) {
                    // Never replayed: a call sent before a drop may have failed since, and its Device mustn't act on it.
                    StreamEvents.DeviceCall -> append(StreamEvents.DeviceCall, ProtocolJson.encodeToString(it.payload), replays = false)
                    // Only a subscription's latest frame replays; it is the one awaiting acknowledgement. Its end supersedes it.
                    Api.ScreenFrame.name, Api.ScreenStatus.name -> append(StreamEvents.Event, ProtocolJson.encodeToString(ServerEvent.serializer(), it),
                        supersedes = "frame:" + (it.payload as? JsonObject)?.get("subscription")?.jsonPrimitive?.contentOrNull)
                    else -> append(StreamEvents.Event, ProtocolJson.encodeToString(ServerEvent.serializer(), it))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Falling behind ends the subscription; closing below makes the client start over.
        }
        close(null)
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

    private suspend fun append(event: String, data: String, replays: Boolean = true, supersedes: String? = null) = lock.withLock {
        if (closed) return@withLock
        val sent = Sent(sequence.value + 1, event, data, supersedes)
        if (replays) {
            if (supersedes != null) buffer.filter { it.supersedes == supersedes }.forEach {
                buffer.remove(it)
                screenBytes -= it.screenBytes
            }
            buffer.addLast(sent)
            screenBytes += sent.screenBytes
            while (buffer.size > limits.buffer) evict(buffer.removeFirst())
            // Past the budget the oldest screen events go first; a connection that hadn't seen one can't resume.
            while (screenBytes > limits.screenBytes) {
                val oldest = buffer.first { it.supersedes != null }
                buffer.remove(oldest)
                evict(oldest)
            }
        }
        sequence.value = sent.sequence
        val connection = current ?: return@withLock
        if (connection.live.trySend(sent).isFailure) {
            connection.end(null)
            detach()
        }
    }

    private fun evict(sent: Sent) {
        evicted = maxOf(evicted, sent.sequence)
        screenBytes -= sent.screenBytes
    }

    /** Ends the stream, telling an attached connection why with a [StreamEvents.Closed] event when [reason] is set. */
    suspend fun close(reason: String?) {
        lock.withLock {
            if (closed) return
            closed = true
            expiry?.cancel()
            current?.end(reason)
            current = null
            release()
        }
        ended(this)
        scope.cancel()
    }
}

/** The gateway's streams by id. */
internal class Streams(private val runtime: OperationRuntime, private val scope: CoroutineScope, val limits: StreamLimits, private val ids: () -> String, private val budgets: GatewayLimits) {
    private val streams = ConcurrentHashMap<String, Stream>()

    private val admission = Mutex()

    operator fun get(id: String): Stream? = streams[id]

    /** Resumes the stream [position] names when it belongs to [credential] and its buffer covers the gap; otherwise opens a new one. */
    suspend fun attach(credential: Credential, views: List<ViewRequest>, position: StreamPosition?, events: Set<String> = emptySet()): Connection? = admission.withLock {
        // Events have no revisions to reset from, so asking for other families starts a new stream.
        if (position != null) streams[position.stream]?.takeIf { it.credential == credential && it.events == events }?.let { existing ->
            existing.connect(views, position.sequence)?.let { return it }
            existing.close(null)
        }
        streams.values.filter { it.credential.value == credential.value }.forEach { it.retire() }
        if (streams.size >= budgets.retainedStreams || streams.values.count { it.credential.value == credential.value } >= budgets.retainedStreamsPerCredential) return null
        val stream = Stream(ids(), credential, events, runtime, scope, limits) { streams.remove(it.id) }.also { streams[it.id] = it }
        stream.start()
        try {
            stream.connect(views, last = null).also { if (it == null) streams.remove(stream.id, stream) }
        } catch (e: Throwable) {
            streams.remove(stream.id, stream)
            withContext(NonCancellable) { stream.close(null) }
            throw e
        }
    }

    suspend fun detach(connection: Connection) = connection.stream.disconnect(connection)
}
