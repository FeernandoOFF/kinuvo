package kinuvo.client

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kinuvo.protocol.requireSecureTransport
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.CatalogVersion
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.connection.BrowserSessionParams
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.operation.Unary
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.DeviceCall
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.IdempotencyKeyHeader
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewFailed
import kinuvo.protocol.runtime.ViewRequest
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kinuvo.sources.Sources
import kinuvo.sources.system
import kotlin.time.Clock
import kinuvo.protocol.voice.CancelVoiceParams
import kinuvo.protocol.voice.VoiceOperations
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class WatchedView<S> internal constructor(val id: String, private val release: suspend () -> Unit) {
    internal val current = MutableStateFlow<S?>(null)
    internal val failure = MutableStateFlow<WireError?>(null)
    internal val resetCount = MutableStateFlow(0)
    val state: StateFlow<S?> = current
    val error: StateFlow<WireError?> = failure
    val resets: StateFlow<Int> = resetCount
    suspend fun close() = release()
}

sealed interface StreamEnd {
    data object Dropped : StreamEnd
    data object Gap : StreamEnd
    data object Overflow : StreamEnd
    data object Idle : StreamEnd
    data class Closed(val error: WireError) : StreamEnd
    /** The Server and this Device share no protocol version; the transport retries every [IncompatibleRetry]. */
    data class Incompatible(val reason: String) : StreamEnd
}

enum class StreamReset { Initial, Resumed, Lost, Epoch, Gap, Overflow, Configuration, Credential, Background }
data class StreamOpening(val opened: StreamOpened, val reason: StreamReset, val generation: Long)

/** One SDK instance. Only [run] retries; [call] and [connect] each make a single attempt. */
class HttpTransport(
    private val baseUrl: String,
    token: String,
    http: HttpClient,
    private val idleTimeout: Duration = 30.seconds,
    private val queueCapacity: Int = 256,
    private val reconnectDelay: (Int) -> Duration = { attempt -> reconnectWait(500.milliseconds * (1 shl attempt.coerceAtMost(5))) },
    private val backgroundScoped: Boolean = false,
    private val browserSession: Boolean = usesBrowserSession,
    private val clock: Clock = Sources.system().clock,
) : SdkTransport {
    // Override even a retry plugin installed by the caller: this instance owns reconnects, and never retries POSTs.
    private val http = http.config { install(HttpRequestRetry) { noRetry() } }
    internal var ownedHttp: HttpClient? = null
    internal var tailcat: TailcatHttpBase? = null
    private val reconnect = Channel<Unit>(Channel.CONFLATED)
    override fun reconnectNow() { reconnect.trySend(Unit) }
    private suspend fun backoff(duration: Duration) { withTimeoutOrNull(duration) { reconnect.receive() } }
    private val lock = Mutex()
    private val owner = Mutex()
    private val rotation = Mutex()
    private val voice = Mutex()
    private val views = LinkedHashMap<String, TransportWatch<*, *, *>>()
    private var nextView = 0L
    private var generation = 0L
    private var position: StreamPosition? = null
    private var predecessor: String? = null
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

    init {
        requireSecureTransport(baseUrl, allowCleartext = true)
        require(queueCapacity > 0 && idleTimeout.isPositive())
        this.http.plugin(HttpSend).intercept { request ->
            val lease = tailcat?.lease(request.url.toString())
            try { execute(request) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { lease?.let { tailcat?.invalidate(it) }; throw e }
        }
    }

    override suspend fun bootstrap(params: BootstrapParams): BootstrapResult {
        checkOpen()
        if (browserSession) {
            exchangeBrowserSession(BrowserSessionParams(params.device, credential.takeUnless { it.isEmpty() || it == "browser-session" },
                params.pairingCode.takeIf { credential.isEmpty() }, params.timeZone, params.catalogMajor))
            replaceCredential("browser-session")
            return BootstrapResult("browser-session", discover())
        }
        val response = http.post("${root()}/auth/device") {
            if (credential.isNotEmpty()) gatewayAuth(baseUrl, credential, browserSession)
            contentType(ContentType.Application.Json)
            setBody(ProtocolJson.encodeToString(BootstrapParams.serializer(), if (credential.isEmpty()) params else params.copy(pairingCode = null)))
        }
        if (response.status.value in listOf(401, 403)) throw AuthException(response.error().message)
        val result = ProtocolJson.decodeFromString(BootstrapResult.serializer(), response.success())
        negotiate(result.connection)
        replaceCredential(result.token)
        return result
    }

    override suspend fun discover(): ConnectionDescription {
        checkOpen()
        val response = http.get("${root()}/catalog") {
            gatewayAuth(baseUrl, credential, browserSession)
            header(CatalogVersion.Header, CatalogVersion.Current)
        }
        if (response.status.value in listOf(401, 403)) throw AuthException(response.error().message)
        return ProtocolJson.decodeFromString(ConnectionDescription.serializer(), response.success()).also(::negotiate)
    }

    override suspend fun rotateToken(): String = rotation.withLock {
        checkOpen()
        if (browserSession) {
            exchangeBrowserSession(BrowserSessionParams(""), rotate = true)
            lock.withLock { invalidate(StreamReset.Credential) }
            return@withLock "browser-session"
        }
        call(DeviceOperations.RotateToken, Unit).also { replaceCredential(it) }
    }

    private suspend fun exchangeBrowserSession(params: BrowserSessionParams, rotate: Boolean = false) {
        val response = http.post("${root()}/auth/${if (rotate) "rotate" else "session"}") {
            gatewayAuth(baseUrl, credential, browserSession)
            contentType(ContentType.Application.Json)
            setBody(ProtocolJson.encodeToString(BrowserSessionParams.serializer(), params))
        }
        if (response.status == HttpStatusCode.Conflict) throw ProtocolMismatchException(
            runCatching { ProtocolJson.decodeFromString(WireError.serializer(), response.bodyAsText()).data?.jsonPrimitive?.intOrNull }.getOrNull())
        if (response.status.value in listOf(401, 403)) throw AuthException("Invalid or expired browser session; pair this Device again")
        response.success()
    }

    private fun negotiate(description: ConnectionDescription) {
        if (description.catalogMajor != CatalogVersion.Current) throw ProtocolMismatchException()
        catalog.value = description
    }

    override suspend fun replaceCredential(token: String) = lock.withLock {
        if (credential == token) return@withLock
        credential = token
        invalidate(StreamReset.Credential)
    }

    override suspend fun <P, R> call(method: RequestType<P, R>, params: P, requestId: String, idempotencyKey: String?): R {
        checkOpen()
        val keyed = (method as? Unary<*, *, *>)?.retry == Retry.Keyed
        require(idempotencyKey == null || keyed) { "Only Retry.Keyed operations accept an idempotency key" }
        val instance = connectedStream.value
        val token = credential
        suspend fun send(): R {
            if (instance != connectedStream.value) throw DisconnectedException()
            return post(method, params, instance, token, requestId, if (keyed) idempotencyKey ?: requestId else null)
        }
        try {
            return if (method.name in OrderedVoice) voice.withLock { send() } else send()
        } catch (e: CancellationException) {
            if (instance != null && (method == VoiceOperations.Transcribe || method == VoiceOperations.Synthesize)) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(5.seconds) { runCatching { post(VoiceOperations.Cancel, CancelVoiceParams(requestId), instance, token, Uuid.random().toString()) } }
                }
            }
            throw e
        }
    }

    private suspend fun <P, R> post(method: RequestType<P, R>, params: P, instance: String?, token: String, requestId: String, key: String? = null): R {
        val response = http.post("${root()}/operations/${method.name}") {
            gatewayAuth(baseUrl, token, browserSession)
            instance?.let { header(StreamEvents.StreamHeader, it) }
            header(StreamEvents.RequestHeader, requestId)
            key?.let { header(IdempotencyKeyHeader, it) }
            contentType(ContentType.Application.Json)
            setBody(ProtocolJson.encodeToString(method.params, params))
        }
        return ProtocolJson.decodeFromString(method.result, response.success())
    }

    override suspend fun answer(call: DeviceCall, answer: DeviceCallAnswer, received: StreamOpening) {
        checkOpen()
        if (opening.value != received || connectedStream.value != received.opened.stream) throw DisconnectedException()
        require(answer.generation == call.generation) { "Answer the Device call's generation" }
        check(remaining(call) > 0) { "The Device call deadline passed" }
        val id = received.opened.stream
        http.post("${root()}/device-calls/${call.id}") {
            gatewayAuth(baseUrl, credential, browserSession)
            header(StreamEvents.StreamHeader, id)
            contentType(ContentType.Application.Json)
            setBody(ProtocolJson.encodeToString(DeviceCallAnswer.serializer(), answer))
        }.success()
    }

    override fun remaining(call: DeviceCall): Long = call.deadline - clock.now().toEpochMilliseconds()

    override suspend fun eventFamilies(names: Set<String>) = lock.withLock {
        require(names.size <= 64)
        if (families == names) return@withLock
        families = names.toSet()
        invalidate(StreamReset.Configuration)
    }

    override suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S, observe: ((ViewChange<S, D>) -> Unit)?): WatchedView<S> = lock.withLock {
        checkOpen()
        val id = "v${++nextView}"
        val watch = TransportWatch(ViewRequest(id, view.name, ProtocolJson.encodeToJsonElement(view.params, params)), view, apply, observe) { unwatch(id) }
        views[id] = watch
        changed()
        watch.watched
    }

    override suspend fun unwatch(id: String) = lock.withLock {
        if (views.remove(id) != null) changed()
    }

    /** The lifecycle host controls only this instance. Leases keep Computer's existing stream connected in the background. */
    override fun setActive(active: Boolean) {
        lifecycle.update { it.copy(active = active) }
    }

    override fun acquireConnectionLease(): ConnectionLease {
        checkOpen()
        val id = Uuid.random().toString()
        lifecycle.update { it.copy(leases = it.leases + id) }
        return ConnectionLease { lifecycle.update { it.copy(leases = it.leases - id) } }
    }

    /** Consumer callbacks accept an event by returning. Only then is its replay cursor advanced. */
    override suspend fun run(
        onEvent: suspend (ServerEvent) -> Unit,
        onOpened: suspend (StreamOpening) -> Unit,
        onDeviceCall: suspend (DeviceCall) -> Unit,
        onEnded: suspend (StreamEnd) -> Unit,
        retry: Boolean,
        initialize: suspend () -> Unit,
    ) = owned {
        var tries = 0
        while (true) {
            try { initialize(); break }
            catch (e: CancellationException) { throw e }
            catch (e: AuthException) { throw e }
            catch (e: Exception) {
                if (!retry) throw e
                if (e is ProtocolMismatchException) onEnded(StreamEnd.Incompatible(e.message.orEmpty()))
                backoff(if (e is ProtocolMismatchException) IncompatibleRetry else reconnectDelay(tries++))
            }
        }
        var established = false
        lifecycle.map { Triple(it.closed, it.active || backgroundScoped || it.leases.isNotEmpty(), it.version) }.distinctUntilChanged().collectLatest { (closed, connected, version) ->
            if (closed) return@collectLatest
            if (!connected) {
                lock.withLock { position = null; reset = StreamReset.Background }
                return@collectLatest
            }
            var tries = 0
            while (true) {
                val end = try { attempt(onEvent, { onOpened(it); established = true; tries = 0 }, onDeviceCall) }
                catch (e: ProtocolMismatchException) {
                    if (!established && !retry) throw e
                    onEnded(StreamEnd.Incompatible(e.message.orEmpty()))
                    delay(IncompatibleRetry)
                    continue
                }
                if (end is StreamEnd.Closed) rotation.withLock {
                    if (lifecycle.value.version != version) return@collectLatest
                    onEnded(end)
                    throw AuthException(end.error.message)
                }
                onEnded(end)
                if (!established && !retry) throw DisconnectedException()
                backoff(reconnectDelay(tries++))
            }
        }
    }

    /** One connection, useful for explicit recovery and transport tests. Cannot overlap [run] or another connection. */
    override suspend fun connect(
        onEvent: suspend (ServerEvent) -> Unit,
        onOpened: suspend (StreamOpening) -> Unit,
        onDeviceCall: suspend (DeviceCall) -> Unit,
    ): StreamEnd = owned { attempt(onEvent, onOpened, onDeviceCall) }

    private suspend fun <T> owned(block: suspend () -> T): T {
        checkOpen()
        check(owner.tryLock()) { "This SDK instance already owns a stream" }
        ownerJob = currentCoroutineContext()[Job]
        try { checkOpen(); return block() }
        finally {
            withContext(NonCancellable) {
                if (lifecycle.value.closed) {
                    releaseStream()
                    clearRegistration()
                    closeHttp()
                }
                tailcat?.close()
            }
            ownerJob = null
            owner.unlock()
        }
    }

    private data class StreamRequest(val views: List<ViewRequest>, val position: StreamPosition?, val events: Set<String>, val previous: String?)

    private suspend fun attempt(onEvent: suspend (ServerEvent) -> Unit, onOpened: suspend (StreamOpening) -> Unit, onDeviceCall: suspend (DeviceCall) -> Unit): StreamEnd {
        val (requests, last, names, previous) = lock.withLock {
            StreamRequest(views.values.map { it.request }, position, families, predecessor)
        }
        var lease: TailcatForward? = null
        try {
            val target = "${root()}/events"
            lease = tailcat?.lease(target)
            return http.prepareGet(target) {
                gatewayAuth(baseUrl, credential, browserSession)
                header(HttpHeaders.Accept, "text/event-stream")
                if (last != null) header(HttpHeaders.LastEventID, last.toString())
                else previous?.let { header(StreamEvents.ReplaceHeader, it) }
                parameter(StreamEvents.ViewsParameter, ProtocolJson.encodeToString(ListSerializer(ViewRequest.serializer()), requests))
                parameter(StreamEvents.EventsParameter, ProtocolJson.encodeToString(ListSerializer(String.serializer()), names.toList()))
            }.execute { response ->
                if (response.status != HttpStatusCode.OK) {
                    val error = response.error()
                    if (error.code == WireErrorCode.ProtocolMismatch) throw ProtocolMismatchException()
                    if (response.status == HttpStatusCode.Conflict && error.code == WireErrorCode.Conflict) {
                        (last?.stream ?: previous)?.let { id ->
                            lock.withLock { position = null; predecessor = null }
                            releaseStream(id)
                        }
                    }
                    return@execute if (response.status.value in listOf(401, 403)) StreamEnd.Closed(error) else StreamEnd.Dropped
                }
                readEventStream(response.bodyAsChannel(), idleTimeout, queueCapacity) { event ->
                    when (event.name) {
                        StreamEvents.Opened -> {
                            val opened = ProtocolJson.decodeFromString(StreamOpened.serializer(), event.data)
                            val notification = lock.withLock {
                                val previous = stream.value
                                val reason = when {
                                    previous == null -> StreamReset.Initial
                                    previous.epoch != opened.epoch -> StreamReset.Epoch
                                    opened.resumed -> StreamReset.Resumed
                                    reset != StreamReset.Initial -> reset
                                    else -> StreamReset.Lost
                                }
                                if (!opened.resumed) position = StreamPosition(opened.stream, 0)
                                predecessor = opened.stream
                                stream.value = opened
                                connectedStream.value = opened.stream
                                reset = StreamReset.Initial
                                StreamOpening(opened, reason, ++generation).also { opening.value = it }
                            }
                            onOpened(notification)
                        }
                        StreamEvents.Snapshot, StreamEvents.Delta -> {
                            val update = ProtocolJson.decodeFromString(ViewEvent.serializer(), event.data)
                            if (!lock.withLock { views[update.view]?.receive(update) ?: true }) throw StreamFailure(StreamEnd.Gap)
                        }
                        StreamEvents.Event -> onEvent(ProtocolJson.decodeFromString(ServerEvent.serializer(), event.data))
                        StreamEvents.DeviceCall -> onDeviceCall(ProtocolJson.decodeFromString(DeviceCall.serializer(), event.data))
                        StreamEvents.ViewFailed -> ProtocolJson.decodeFromString(ViewFailed.serializer(), event.data).let { failed ->
                            lock.withLock { views[failed.view]?.fail(failed.error) }
                        }
                        StreamEvents.Closed -> throw StreamFailure(StreamEnd.Closed(ProtocolJson.decodeFromString(WireError.serializer(), event.data)))
                    }
                    StreamPosition.parse(event.id)?.let { accepted -> lock.withLock { position = accepted } }
                }
                StreamEnd.Dropped
            }.also { if (it == StreamEnd.Dropped || it == StreamEnd.Idle) lease?.let { tailcat?.invalidate(it) } }
        } catch (e: CancellationException) { throw e }
        catch (e: ProtocolMismatchException) { throw e }
        catch (e: Exception) {
            val end = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<StreamFailure>().firstOrNull()?.end ?: StreamEnd.Dropped
            if (end == StreamEnd.Gap || end == StreamEnd.Overflow) lock.withLock {
                position = null
                reset = if (end == StreamEnd.Gap) StreamReset.Gap else StreamReset.Overflow
            }
            if (end == StreamEnd.Dropped || end == StreamEnd.Idle) lease?.let { tailcat?.invalidate(it) }
            return end
        } finally {
            connectedStream.value = null
            val state = lifecycle.value
            if (!state.closed && !state.active && !backgroundScoped && state.leases.isEmpty()) withContext(NonCancellable) { releaseStream() }
        }
    }

    private suspend fun releaseStream(id: String? = stream.value?.stream) {
        if (id == null) return
        val base = if (tailcat == null) baseUrl.trimEnd('/') else tailcat?.currentUrl() ?: return
        withTimeoutOrNull(5.seconds) {
            runCatching { http.post("$base/events/$id/close") { gatewayAuth(baseUrl, credential, browserSession) } }
        }
    }

    private fun closeHttp() { http.close(); ownedHttp?.close() }

    override fun close() {
        lifecycle.update { it.copy(closed = true) }
        val owner = ownerJob
        if (owner != null) owner.cancel() else closeHttp()
    }

    override suspend fun dispose() {
        val job = ownerJob
        close()
        if (job != currentCoroutineContext()[Job]) job?.cancelAndJoin()
        clearRegistration()
        tailcat?.close()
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
            position = null
            predecessor = null
        }
    }

    private fun checkOpen() = check(!lifecycle.value.closed) { "HTTP transport is closed" }
    private suspend fun root() = tailcat?.url() ?: baseUrl.trimEnd('/')
    private fun changed() { lifecycle.update { it.copy(version = it.version + 1) } }
    private fun invalidate(reason: StreamReset) { position = null; reset = reason; changed() }

    private suspend fun HttpResponse.success(): String {
        if (status != HttpStatusCode.OK && status != HttpStatusCode.NoContent) {
            val error = error()
            if (error.code == WireErrorCode.ProtocolMismatch) throw ProtocolMismatchException()
            throw error.toException()
        }
        return bodyAsText()
    }

    private suspend fun HttpResponse.error(): WireError = try { ProtocolJson.decodeFromString(WireError.serializer(), bodyAsText()) }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { WireError(WireErrorCode.Internal, "HTTP ${status.value}") }


}

class ConnectionLease internal constructor(private val release: () -> Unit) : AutoCloseable {
    private val closed = MutableStateFlow(false)
    override fun close() { if (closed.compareAndSet(false, true)) release() }
}

private val OrderedVoice = setOf(VoiceOperations.CallStart, VoiceOperations.CallPeer, VoiceOperations.CallPause,
    VoiceOperations.CallResume, VoiceOperations.CallEnd).map { it.name }.toSet()

internal fun httpTransport(baseUrl: String, token: String, allowCleartext: Boolean = false, tailcat: TailcatHttpBase? = null, backgroundScoped: Boolean = false): HttpTransport {
    if (tailcat == null) requireSecureTransport(baseUrl, allowCleartext)
    val http = httpClient {}
    return try { HttpTransport(baseUrl, token, http, backgroundScoped = backgroundScoped).also { it.tailcat = tailcat; it.ownedHttp = http } }
    catch (e: Throwable) { http.close(); throw e }
}
