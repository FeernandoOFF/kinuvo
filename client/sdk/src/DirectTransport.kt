package kinuvo.client

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.operation.Unary
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.*
import kinuvo.protocol.voice.CancelVoiceParams
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.sources.Sources
import kinuvo.sources.system
import kotlinx.coroutines.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** A direct runtime port. Every opening is fresh; nothing is replayed after its attachment ends. */
class DirectTransport(
    private val runtime: OperationRuntime,
    token: String,
    private val backgroundScoped: Boolean = false,
    private val clock: Clock = Sources.system().clock,
    private val dispatcher: CoroutineDispatcher = Sources.system().dispatchers.default,
) : SdkTransport {
    private val bootstrap = requireNotNull(runtime as? BootstrapRuntime) { "The runtime must support bootstrap" }
    private val reconnect = Channel<Unit>(Channel.CONFLATED)
    override fun reconnectNow() { reconnect.trySend(Unit) }
    private suspend fun backoff(duration: Duration) { withTimeoutOrNull(duration) { reconnect.receive() } }
    private val lock = Mutex()
    private val owner = Mutex()
    private val voice = Mutex()
    private val rotation = Mutex()
    private val views = LinkedHashMap<String, TransportWatch<*, *, *>>()
    private var nextView = 0L
    private var generation = 0L
    private var families = emptySet<String>()
    private var reset = StreamReset.Initial
    private data class Lifecycle(val active: Boolean = true, val leases: Set<String> = emptySet(), val version: Long = 0, val closed: Boolean = false)
    private val lifecycle = MutableStateFlow(Lifecycle())
    @Volatile private var credential = token
    @Volatile private var ownerJob: Job? = null
    override val stream: StateFlow<StreamOpened?> field = MutableStateFlow(null)
    override val opening: StateFlow<StreamOpening?> field = MutableStateFlow(null)
    override val connectedStream: StateFlow<String?> field = MutableStateFlow(null)
    override val catalog: StateFlow<ConnectionDescription?> field = MutableStateFlow(null)

    override suspend fun bootstrap(params: BootstrapParams): BootstrapResult = withContext(dispatcher) {
        checkOpen()
        bootstrap.bootstrap(
            if (credential.isEmpty()) params else params.copy(pairingCode = null), credential.takeIf { it.isNotEmpty() }?.let(::Credential)
        ).value(authentication = true).also { negotiate(it.connection); replaceCredential(it.token) }
    }

    override suspend fun discover(): ConnectionDescription = withContext(dispatcher) {
        checkOpen()
        bootstrap.describe(Credential(credential), CatalogVersion.Current).value(authentication = true).also(::negotiate)
    }

    private fun negotiate(description: ConnectionDescription) {
        if (description.catalogMajor != CatalogVersion.Current) throw ProtocolMismatchException()
        catalog.value = description
    }

    override suspend fun rotateToken(): String = rotation.withLock {
        call(DeviceOperations.RotateToken, Unit).also { replaceCredential(it) }
    }

    override suspend fun replaceCredential(token: String) = lock.withLock {
        checkOpen()
        if (credential != token) { credential = token; changed(StreamReset.Credential) }
    }

    override suspend fun <P, R> call(method: RequestType<P, R>, params: P, requestId: String, idempotencyKey: String?): R {
        checkOpen()
        val keyed = (method as? Unary<*, *, *>)?.retry == Retry.Keyed
        require(idempotencyKey == null || keyed) { "Only Retry.Keyed operations accept an idempotency key" }
        // No catalog command is keyed yet; don't silently promise gateway-owned deduplication.
        require(!keyed) { "Direct keyed commands need a runtime retry store" }
        val instance = connectedStream.value
        val token = Credential(credential)
        suspend fun send(): R {
            if (instance != connectedStream.value) throw DisconnectedException()
            return withContext(dispatcher) {
                ProtocolJson.decodeFromJsonElement(method.result,
                    runtime.invoke(method.name, ProtocolJson.encodeToJsonElement(method.params, params), token, instance, requestId).value())
            }
        }
        try { return if (method.name in Ordered) voice.withLock { send() } else send() }
        catch (e: CancellationException) {
            if (instance != null && (method == VoiceOperations.Transcribe || method == VoiceOperations.Synthesize)) withContext(NonCancellable) {
                withTimeoutOrNull(5.seconds) { withContext(dispatcher) { runtime.invoke(VoiceOperations.Cancel.name,
                    ProtocolJson.encodeToJsonElement(VoiceOperations.Cancel.params, CancelVoiceParams(requestId)), token, instance, Uuid.random().toString()) } }
            }
            throw e
        }
    }

    override suspend fun answer(call: DeviceCall, answer: DeviceCallAnswer, received: StreamOpening) {
        checkOpen()
        if (opening.value != received || connectedStream.value != received.opened.stream) throw DisconnectedException()
        require(answer.generation == call.generation) { "Answer the Device call's generation" }
        check(remaining(call) > 0) { "The Device call deadline passed" }
        withContext(dispatcher) { runtime.answer(call.id, answer, Credential(credential), received.opened.stream).value() }
    }

    override fun remaining(call: DeviceCall) = call.deadline - clock.now().toEpochMilliseconds()

    override suspend fun eventFamilies(names: Set<String>) = lock.withLock {
        require(names.size <= 64)
        if (families != names) { families = names.toSet(); changed(StreamReset.Configuration) }
    }

    override suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S, observe: ((ViewChange<S, D>) -> Unit)?): WatchedView<S> = lock.withLock {
        checkOpen()
        val id = "v${++nextView}"
        val watch = TransportWatch(ViewRequest(id, view.name, ProtocolJson.encodeToJsonElement(view.params, params)), view, apply, observe) { unwatch(id) }
        views[id] = watch
        changed(StreamReset.Configuration)
        watch.watched
    }

    override suspend fun unwatch(id: String) = lock.withLock {
        if (views.remove(id) != null) changed(StreamReset.Configuration)
    }

    override fun setActive(active: Boolean) { lifecycle.update { it.copy(active = active) } }
    override fun acquireConnectionLease(): ConnectionLease {
        checkOpen()
        val id = Uuid.random().toString()
        lifecycle.update { it.copy(leases = it.leases + id) }
        return ConnectionLease { lifecycle.update { it.copy(leases = it.leases - id) } }
    }

    override suspend fun run(onEvent: suspend (ServerEvent) -> Unit, onOpened: suspend (StreamOpening) -> Unit,
                             onDeviceCall: suspend (DeviceCall) -> Unit, onEnded: suspend (StreamEnd) -> Unit,
                             retry: Boolean, initialize: suspend () -> Unit): Unit = owned {
        var tries = 0
        while (true) {
            try { initialize(); break }
            catch (e: CancellationException) { throw e }
            catch (e: AuthException) { throw e }
            catch (e: Exception) {
                if (!retry) throw e
                if (e is ProtocolMismatchException) onEnded(StreamEnd.Incompatible(e.message.orEmpty()))
                backoff(if (e is ProtocolMismatchException) IncompatibleRetry else reconnectWait(500.milliseconds * (1 shl tries++.coerceAtMost(5))))
            }
        }
        var established = false
        lifecycle.map { Triple(it.closed, it.active || backgroundScoped || it.leases.isNotEmpty(), it.version) }.distinctUntilChanged().collectLatest { (closed, active, version) ->
            if (closed) return@collectLatest
            if (!active) { lock.withLock { reset = StreamReset.Background }; return@collectLatest }
            var tries = 0
            while (true) {
                val end = attempt(onEvent, { onOpened(it); established = true; tries = 0 }, onDeviceCall)
                if (end is StreamEnd.Closed) rotation.withLock {
                    if (lifecycle.value.version != version) return@collectLatest
                    onEnded(end)
                    throw AuthException(end.error.message)
                }
                onEnded(end)
                if (!established && !retry) throw DisconnectedException()
                backoff(reconnectWait(500.milliseconds * (1 shl tries++.coerceAtMost(5))))
            }
        }
    }

    override suspend fun connect(onEvent: suspend (ServerEvent) -> Unit, onOpened: suspend (StreamOpening) -> Unit,
                                 onDeviceCall: suspend (DeviceCall) -> Unit): StreamEnd = owned { attempt(onEvent, onOpened, onDeviceCall) }

    private suspend fun <T> owned(block: suspend () -> T): T {
        checkOpen()
        check(owner.tryLock()) { "This SDK instance already owns a stream" }
        ownerJob = currentCoroutineContext()[Job]
        try { checkOpen(); return withContext(dispatcher) { block() } }
        finally {
            if (lifecycle.value.closed) clearRegistration()
            ownerJob = null
            owner.unlock()
        }
    }

    private suspend fun attempt(onEvent: suspend (ServerEvent) -> Unit, onOpened: suspend (StreamOpening) -> Unit,
                                onDeviceCall: suspend (DeviceCall) -> Unit): StreamEnd {
        val token = Credential(credential)
        val id = Uuid.random().toString()
        val (requests, names) = lock.withLock { views.values.map { it.request } to families }
        try {
            return coroutineScope {
                if (runtime.capabilities(token) == null) return@coroutineScope StreamEnd.Closed(Unauthenticated)
                val attachment = runtime.attach(token, id)
                try {
                    coroutineScope {
                        val queue = Channel<suspend () -> Unit>(256)
                        fun offer(block: suspend () -> Unit) {
                            if (!queue.trySend(block).isSuccess) throw StreamFailure(StreamEnd.Overflow)
                        }
                        val events = runtime.events(names, token, id).value(authentication = true)
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            events.collect { event ->
                                offer {
                                    if (event.name == StreamEvents.DeviceCall) onDeviceCall(ProtocolJson.decodeFromJsonElement(DeviceCall.serializer(), event.payload))
                                    else onEvent(event)
                                }
                            }
                            throw StreamFailure(StreamEnd.Dropped)
                        }
                        launch {
                            runtime.awaitInvalid(token)
                            throw StreamFailure(StreamEnd.Closed(Unauthenticated))
                        }
                        val notification = lock.withLock {
                            val previous = stream.value
                            val opened = StreamOpened(id, runtime.epoch, resumed = false)
                            val reason = when {
                                previous == null -> StreamReset.Initial
                                previous.epoch != opened.epoch -> StreamReset.Epoch
                                reset != StreamReset.Initial -> reset
                                else -> StreamReset.Lost
                            }
                            stream.value = opened
                            connectedStream.value = id
                            reset = StreamReset.Initial
                            StreamOpening(opened, reason, ++generation).also { opening.value = it }
                        }
                        onOpened(notification)
                        for (request in requests) launch {
                            try {
                                when (val opened = runtime.open(request.operation, request.params, token)) {
                                    is Outcome.Failed -> lock.withLock { views[request.id]?.fail(opened.error) }
                                    is Outcome.Ok -> opened.value.collect { update ->
                                        offer {
                                            val event = when (update) {
                                                is ViewUpdate.Snapshot -> ViewEvent(request.id, notification.opened.epoch, update.revision, payload = update.payload)
                                                is ViewUpdate.Delta -> ViewEvent(request.id, notification.opened.epoch, update.revision, update.base, update.payload)
                                            }
                                            if (!lock.withLock { views[request.id]?.receive(event) ?: true }) throw StreamFailure(StreamEnd.Gap)
                                        }
                                    }
                                }
                            }
                            catch (e: CancellationException) { throw e }
                            catch (e: StreamFailure) { throw e }
                            catch (_: Exception) {
                                offer { lock.withLock { views[request.id]?.fail(WireError(WireErrorCode.Internal, "The view failed")) } }
                            }
                        }
                        for (accept in queue) accept()
                        StreamEnd.Dropped
                    }
                } finally { withContext(NonCancellable) { attachment.detach() } }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: AuthException) { return StreamEnd.Closed(Unauthenticated) }
        catch (e: Exception) {
            val end = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<StreamFailure>().firstOrNull()?.end ?: StreamEnd.Dropped
            lock.withLock { reset = when (end) { StreamEnd.Gap -> StreamReset.Gap; StreamEnd.Overflow -> StreamReset.Overflow; else -> StreamReset.Lost } }
            return end
        } finally { connectedStream.value = null }
    }

    override fun close() { lifecycle.update { it.copy(closed = true) }; credential = ""; ownerJob?.cancel() }
    override suspend fun dispose() {
        val job = ownerJob
        close()
        if (job != currentCoroutineContext()[Job]) job?.cancelAndJoin()
        clearRegistration()
    }

    private suspend fun clearRegistration() = withContext(NonCancellable) {
        lock.withLock {
            views.clear()
            families = emptySet()
            credential = ""
            stream.value = null
            opening.value = null
            catalog.value = null
            connectedStream.value = null
        }
    }
    private fun checkOpen() = check(!lifecycle.value.closed) { "Direct transport is closed" }
    private fun changed(reason: StreamReset) { reset = reason; lifecycle.update { it.copy(version = it.version + 1) } }

    private companion object {
        val Unauthenticated = WireError(WireErrorCode.Unauthenticated, "Invalid or expired credential")
        val Ordered = setOf(VoiceOperations.CallStart, VoiceOperations.CallPeer, VoiceOperations.CallPause, VoiceOperations.CallResume, VoiceOperations.CallEnd).map { it.name }.toSet()
    }
}

private fun <T> Outcome<T>.value(authentication: Boolean = false): T = when (this) {
    is Outcome.Ok -> value
    is Outcome.Failed -> {
        if (authentication && error.code in setOf(WireErrorCode.Unauthenticated, WireErrorCode.Forbidden)) throw AuthException(error.message)
        if (error.code == WireErrorCode.ProtocolMismatch) throw ProtocolMismatchException()
        throw error.toException()
    }
}
