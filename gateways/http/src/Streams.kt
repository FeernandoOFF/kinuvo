package kinuvo.gateways.http

import kinuvo.protocol.operation.Capability
import kinuvo.protocol.screen.ScreenOperations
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
import co.touchlab.stately.collections.ConcurrentMutableMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
internal class Sent(val sequence: Long, val event: String, val data: String, val supersedes: String? = null, val view: String? = null) {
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

internal class AttachedStream : Exception()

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
    private val authorizedViews = HashMap<String, ViewRequest>()
    private var current: Connection? = null
    private var expiry: Job? = null
    private var closed = false
    private var released: Job? = null
    private val finished = CompletableDeferred<Unit>()
    /** The last transport sequence; tests wait on it. */
    val sequence: StateFlow<Long> field = MutableStateFlow(0L)

    init {
        scope.coroutineContext[Job]!!.invokeOnCompletion {
            parent.launch(NonCancellable) {
                lock.withLock { closeLocked(null) }
                released?.join()
                ended(this@Stream)
                finished.complete(Unit)
            }
        }
    }

    fun start() {
        scope.launch {
            runtime.awaitInvalid(credential)
            close(ProtocolJson.encodeToString(WireError.serializer(), Unauthenticated))
        }
    }

    /** Attaches a connection that last saw [last], or a fresh one when null; null when the buffer no longer covers [last]. */
    suspend fun connect(requests: List<ViewRequest>, last: Long?): Connection? {
        if (!authorize()) return null
        return lock.withLock {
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
            // A dropped or replaced view's buffered frames were authorized for its old request; they never replay.
            val dropped = views.filter { (id, view) -> requests.none { it.id == id && it == view.first } }.keys.toSet()
            buffer.removeAll { it.view in dropped }
            val replay = if (last != null) buffer.filter { it.sequence > last } else emptyList()
            views.keys.filter { id -> requests.none { it.id == id } }.forEach { views.remove(it)?.second?.cancel(); authorizedViews.remove(it) }
            requests.filter { views[it.id]?.first != it }.forEach { request ->
                views.remove(request.id)?.second?.cancel()
                authorizedViews.remove(request.id)
                views[request.id] = request to scope.launch { serve(request) }
            }
            Connection(this, last != null, replay, Channel(limits.buffer)).also { current = it }
        }
    }

    suspend fun authorize(): Boolean = authorize(lock.withLock { authorizedViews.values.toList() })

    private suspend fun authorize(requests: List<ViewRequest>): Boolean {
        val granted = runtime.capabilities(credential)
        val error = if (granted == null) Unauthenticated else if (Capability.Link in granted) requests.firstNotNullOfOrNull {
            (runtime.authorizeView(it.operation, it.params, credential) as? Outcome.Failed)?.error
        } else null
        if (error == null) return true
        close(ProtocolJson.encodeToString(WireError.serializer(), error))
        return false
    }

    suspend fun disconnect(connection: Connection) {
        val closing = lock.withLock {
            connection.end(null)
            if (current === connection && !closed) detach()
            closed
        }
        if (closing) awaitClosed()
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
        val previous = released
        released = parent.launch(NonCancellable) { previous?.join(); held.detach() }
    }

    /** Waits for the runtime's watches, control, voice and presence to finish closing. */
    suspend fun awaitClosed() {
        finished.await()
    }

    suspend fun replace(): Boolean = lock.withLock {
        if (!closed && current != null) return false
        closeLocked(null)
        scope.cancel()
        true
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
                    ScreenOperations.ScreenFrame.name, ScreenOperations.ScreenStatus.name -> append(StreamEvents.Event, ProtocolJson.encodeToString(ServerEvent.serializer(), it),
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
                is Outcome.Ok -> {
                    lock.withLock { if (current(request)) authorizedViews[request.id] = request }
                    opened.value.collect { update ->
                        val (event, base) = when (update) {
                            is ViewUpdate.Snapshot -> StreamEvents.Snapshot to null
                            is ViewUpdate.Delta -> StreamEvents.Delta to update.base
                        }
                        val payload = when (update) {
                            is ViewUpdate.Snapshot -> update.payload
                            is ViewUpdate.Delta -> update.payload
                        }
                        append(event, ProtocolJson.encodeToString(ViewEvent.serializer(), ViewEvent(request.id, runtime.epoch, update.revision, base, payload)), view = request)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(request, WireError(WireErrorCode.Internal, "The view failed"))
        }
    }

    private suspend fun failed(request: ViewRequest, error: WireError) =
        append(StreamEvents.ViewFailed, ProtocolJson.encodeToString(ViewFailed.serializer(), ViewFailed(request.id, error)), view = request)

    /** Whether [request] still owns its view id; a cancelled collector may take the lock after its view was replaced. */
    private fun current(request: ViewRequest) = views[request.id]?.first === request

    private suspend fun append(event: String, data: String, replays: Boolean = true, supersedes: String? = null, view: ViewRequest? = null) = lock.withLock {
        if (closed || view != null && !current(view)) return@withLock
        val sent = Sent(sequence.value + 1, event, data, supersedes, view?.id)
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
            closeLocked(reason)
        }
        scope.cancel()
    }

    private fun closeLocked(reason: String?) {
        if (closed) return
        closed = true
        expiry?.cancel()
        current?.end(reason)
        current = null
        release()
    }
}

/** The gateway's streams by id. */
internal class Streams(private val runtime: OperationRuntime, private val scope: CoroutineScope, val limits: StreamLimits, private val ids: () -> String, private val budgets: GatewayLimits) {
    private val streams = ConcurrentMutableMap<String, Stream>()

    private val admission = Mutex()

    operator fun get(id: String): Stream? = streams[id]

    private val replacing = HashSet<String>()

    /** Resumes [position], or retires only [replace] before a fresh opening; null while replacement cleanup is pending. */
    suspend fun attach(credential: Credential, views: List<ViewRequest>, position: StreamPosition?, events: Set<String> = emptySet(), replace: String? = null): Connection? {
        val predecessor = admission.withLock {
            val previous = position?.stream ?: replace
            val existing = previous?.let(streams::get)?.takeIf { it.credential == credential }
            if (existing != null) {
                if (existing.id in replacing) return null
                if (position != null && existing.events == events) existing.connect(views, position.sequence)?.let { return it }
                if (!existing.replace()) throw AttachedStream()
                replacing.add(existing.id)
            }
            existing
        }
        if (predecessor != null) {
            try {
                val closed = withTimeoutOrNull(limits.replacementTimeout) {
                    predecessor.close(null)
                    predecessor.awaitClosed()
                    true
                } ?: false
                if (!closed) return null
            } finally {
                withContext(NonCancellable) { admission.withLock { replacing.remove(predecessor.id) } }
            }
        }
        return admission.withLock {
            if (streams.size >= budgets.retainedStreams || streams.block { map -> map.values.count { it.credential.value == credential.value } } >= budgets.retainedStreamsPerCredential) return null
            val stream = Stream(ids(), credential, events, runtime, scope, limits) { streams.remove(it.id) }.also { streams[it.id] = it }
            stream.start()
            try {
                stream.connect(views, last = null).also { if (it == null) streams.block { if (it[stream.id] === stream) it.remove(stream.id) } }
            } catch (e: Throwable) {
                withContext(NonCancellable) { stream.close(null) }
                throw e
            }
        }
    }

    suspend fun close(credential: Credential, id: String): Boolean {
        val stream = streams[id]?.takeIf { it.credential == credential } ?: return false
        stream.close(null)
        stream.awaitClosed()
        return true
    }

    suspend fun detach(connection: Connection) = connection.stream.disconnect(connection)
}
