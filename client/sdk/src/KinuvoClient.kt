package kinuvo.client

import kotlin.time.Duration
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds
import arrow.resilience.Schedule
import arrow.core.Either
import kinuvo.protocol.*
import kinuvo.protocol.computer.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.DeviceCall
import kinuvo.protocol.device.*
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.surface.*
import kinuvo.protocol.surface.SurfaceOperations
import kinuvo.protocol.voice.*
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.concurrent.Volatile
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private val log = KotlinLogging.logger("kinuvo.client")

sealed interface ConnectionState {
    data object Connecting : ConnectionState
    data class Connected(val serverName: String) : ConnectionState
    /**
     * [rejected] when the Server refused the token, e.g. because the Device was revoked; it won't reconnect. [incompatible]
     * when the Server and this Device share no protocol version; it retries every [IncompatibleRetry] in case one updates.
     */
    data class Disconnected(val reason: String, val rejected: Boolean = false, val incompatible: Boolean = false) : ConnectionState
}

/** Reconnect attempts back off exponentially from half a second. */
internal val ReconnectBackoff = Schedule.exponential<Unit>(500.milliseconds)

/** How long to wait before retrying a Server that shares no protocol version with this Device. */
internal val IncompatibleRetry = 1.minutes

/** The wait before the next reconnect attempt: [scheduled] capped at ten seconds, then cut by up to half so Devices don't reconnect in step. */
internal fun reconnectWait(scheduled: Duration, random: Random = Random): Duration = minOf(scheduled, 10.seconds) * random.nextDouble(0.5, 1.0)

/** Thrown when the Server refuses the token or pairing code; retrying won't help. */
class AuthException(message: String) : Exception(message)

/** The Server and this Device share no protocol version; [server] is the range the Server speaks, when it says. */
class ProtocolMismatchException(val server: ProtocolRange? = null) : Exception(when {
    server != null && server.current < ProtocolVersion.Minimum -> "This Server is too old for this app. Update the Server."
    server != null && server.minimum > ProtocolVersion.Current -> "This app is too old for this Server. Update the app."
    else -> "This app and the Server can't talk to each other. Update both to their latest versions."
})

/** How long a read that reached a connecting Device waits for the Server's answer to Connect before it says the Device is unavailable. */
private const val CONNECT_ANSWER_WAIT_MILLIS = 10_000L

/** A request that failed because the connection is down; the client retries on its own. */
class DisconnectedException(message: String = "Disconnected") : IllegalStateException(message)

/**
 * A connection to a Kinuvo server: typed request/response calls plus server events.
 * Reconnects automatically with the token received on the first successful connect.
 */
@OptIn(ExperimentalAtomicApi::class)
class KinuvoClient(
    private val url: String,
    private val device: String,
    token: String? = null,
    private val pairingCode: String? = null,
    private val onToken: (String) -> Unit = {},
    private val timeZone: String? = null,
    private val deviceTools: () -> Set<DeviceToolKind> = { emptySet() },
    private val uiCatalogs: List<UiCatalog> = emptyList(),
    private val deviceRead: suspend (DeviceToolRequest) -> DeviceToolResult = { DeviceToolResult(DeviceToolStatus.Unsupported) },
    /** Controls this Device's screen; unlike reads, it works while the app is in the background. */
    private val computer: suspend (ComputerRequest) -> ComputerResult = { ComputerResult(DeviceToolStatus.Unsupported) },
    private val connection: (suspend () -> FrameConnection)? = null,
    /** Lets a public Server be reached over plain ws://, e.g. a linked Server without TLS. */
    private val allowCleartext: Boolean = false,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** False for a temporary connection that must leave the Device's tool registration to the foreground one. */
    private val registerDeviceTools: Boolean = true,
    /** Explicit stream transport only; shipped callers keep the WebSocket. */
    private val transport: SdkTransport? = null,
) {
    private val http by lazy { httpClient { install(WebSockets) { maxFrameSize = MAX_FRAME_SIZE; pingIntervalMillis = 15_000 } } }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val pending = mutableMapOf<String, CompletableDeferred<Frame.Response>>()
    private val ids = AtomicLong(0)
    private val _events = MutableSharedFlow<Frame.Event>(extraBufferCapacity = 1024)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    @Volatile private var ready: CompletableDeferred<Unit>? = null
    private var session: FrameConnection? = null
    private var token: String? = token
    private var loop: Job? = null
    private val reconnect = Channel<Unit>(Channel.CONFLATED)

    fun reconnectNow() { if (state.value !is ConnectionState.Connected) reconnect.trySend(Unit) }
    val foreground: StateFlow<Boolean>
        field = MutableStateFlow(true)
    private val viewing = MutableStateFlow<SessionId?>(null)
    private val presence = Mutex()
    /** Keeps within the Server's limit, leaving one for a voice cancel sent while its request is still open. */
    private val slots = Semaphore(MAX_CONCURRENT_REQUESTS - 1)

    val state: StateFlow<ConnectionState> = _state
    val events: SharedFlow<Frame.Event> = _events
    val streamOpenings get() = transport?.opening

    fun servesView(name: String): Boolean = transport?.catalog?.value?.operations?.any { it.name == name } == true

    suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S): WatchedView<S> =
        requireNotNull(transport).watch(view, params, apply)
    var lastConnect: ConnectResult? = null; private set

    /** Replaces this Device's credential while keeping its identity. */
    suspend fun rotateToken() {
        transport?.let {
            token = it.rotateToken().also(onToken)
            lastConnect = lastConnect?.copy(token = requireNotNull(token))
            return
        }
        if (token == "browser-session" && connection == null) {
            loop?.cancelAndJoin()
            try { http.prepareConnect(url, ConnectParams(device), rotate = true) }
            catch (e: Exception) { currentCoroutineContext().ensureActive(); connect(); throw e }
            connect()
            return
        }
        token = call(DeviceOperations.RotateToken, Unit).also(onToken)
        lastConnect = lastConnect?.copy(token = requireNotNull(token))
    }

    /**
     * Connects (pairing on first use) and keeps the connection alive until [close]. Throws [AuthException] on bad credentials,
     * or whatever stopped the first attempt; with [retry], only bad credentials stop it before it first connects.
     */
    suspend fun connect(retry: Boolean = false): ConnectResult {
        transport?.let { return connectTransport(it, retry) }
        val first = CompletableDeferred<ConnectResult>()
        loop = scope.launch {
            var backoff = ReconnectBackoff.step
            var version = ProtocolVersion.Current
            var attempts = 0
            while (isActive) {
                attempts++
                _state.value = ConnectionState.Connecting
                var incompatible = false
                val connected = CompletableDeferred<Unit>()
                ready = connected
                var socket: FrameConnection? = null
                var reader: Job? = null
                try {
                    val params = ConnectParams(device, token, if (token == null) pairingCode else null, timeZone, deviceTools(), version, ProtocolVersion.Minimum, registerDeviceTools, tolerantEntries = true)
                    val prepared = if (connection == null) { requireSecureTransport(url, allowCleartext); http.prepareConnect(url, params) } else params
                    val ws = connection?.invoke() ?: http.connection(url)
                    socket = ws
                    session = ws
                    reader = launch {
                        try { read(ws) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { }
                        finally { withContext(NonCancellable) { if (session === ws) failPending() } }
                    }
                    val result = dispatchRequest(Api.Connect, prepared)
                    token = result.token.also(onToken)
                    if (uiCatalogs.isNotEmpty()) exchange(SurfaceOperations.Catalogs, SurfaceCatalogsParams(uiCatalogs))
                    lastConnect = result
                    connected.complete(Unit)
                    _state.value = ConnectionState.Connected(result.serverName)
                    log.info { "server.connected protocol=$version attempts=$attempts" }
                    attempts = 0
                    sendPresence()
                    first.complete(result)
                    backoff = ReconnectBackoff.step
                    reader.join()
                    log.warn { "server.disconnected: the connection was lost" }
                    _state.value = ConnectionState.Disconnected("Connection lost")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ProtocolMismatchException) {
                    // A Server that doesn't say what it speaks only takes its own version, so try older ones this Device speaks.
                    if (e.server == null && version > ProtocolVersion.Minimum) { version--; continue }
                    version = ProtocolVersion.Current
                    log.warn { "server.incompatible: ${e.message?.take(200)}" }
                    _state.value = ConnectionState.Disconnected(e.message.orEmpty(), incompatible = true)
                    if (!first.isCompleted && !retry) { first.completeExceptionally(e); return@launch }
                    incompatible = true
                } catch (e: AuthException) {
                    log.warn { "server.rejected: ${e.message?.take(200)}" }
                    _state.value = ConnectionState.Disconnected(e.message ?: "Unauthorized", rejected = true)
                    first.completeExceptionally(e)
                    return@launch
                } catch (e: Exception) {
                    // Retries back off for as long as the Server is away, so only the first failure of an outage is a warning.
                    if (attempts <= 1) log.warn { "server.connect.failed: ${e::class.simpleName}: ${e.message?.take(200)}" }
                    else log.debug { "server.connect.failed attempt=$attempts: ${e::class.simpleName}" }
                    _state.value = ConnectionState.Disconnected(e.userMessage)
                    if (!first.isCompleted && !retry) { first.completeExceptionally(e); return@launch }
                } finally {
                    withContext(NonCancellable) {
                        connected.completeExceptionally(DisconnectedException())
                        if (ready === connected) ready = null
                        reader?.cancelAndJoin()
                        runCatching { socket?.close() }
                        if (session === socket) session = null
                        failPending()
                    }
                }
                if (incompatible) { delay(IncompatibleRetry); continue }
                val next = backoff(Unit) as? Schedule.Decision.Continue ?: return@launch
                backoff = next.step
                withTimeoutOrNull(reconnectWait(next.delay)) { reconnect.receive() }
            }
        }
        return first.await()
    }

    suspend fun <P, R> call(method: RequestType<P, R>, params: P): R = dispatchRequest(method, params)

    suspend fun updateDeviceTools() {
        if (registerDeviceTools) call(DeviceOperations.Tools, DeviceToolsParams(deviceTools()))
    }

    /** Whether the app is in the foreground; while it isn't, the Server notifies instead of counting this client as watching. */
    fun setActive(active: Boolean) {
        if (foreground.value == active) return
        foreground.value = active
        transport?.setActive(active)
        updatePresence()
    }

    fun setViewing(sessionId: SessionId?) {
        if (viewing.value == sessionId) return
        viewing.value = sessionId
        updatePresence()
    }

    private fun updatePresence() {
        // One at a time, each sending the latest value, so the Server ends up with the last one.
        scope.launch { Either.catch { sendPresence() } }
    }

    private suspend fun sendPresence() = presence.withLock { dispatchRequest(DeviceOperations.Presence, PresenceParams(foreground.value, viewing.value.takeIf { foreground.value })) }

    /** Sends an event the Server takes without replying, e.g. live call audio. */
    suspend fun <T> emit(type: EventType<T>, payload: T) {
        val ws = session ?: throw DisconnectedException("Not connected")
        ws.send(Frame.Event(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload), 0))
    }

    fun <T> events(type: EventStream<T>): Flow<T> =
        _events.filter { it.event == type.name }.map { ProtocolJson.decodeFromJsonElement(type.payload, it.payload) }

    fun acquireConnectionLease(): ConnectionLease = transport?.acquireConnectionLease() ?: ConnectionLease {}

    fun close() {
        token = null
        lastConnect = null
        transport?.close()
        loop?.cancel()
        scope.launch { runCatching { session?.close() } }.invokeOnCompletion { scope.cancel(); if (connection == null && transport == null) http.close() }
    }

    suspend fun dispose() {
        close()
        transport?.dispose()
        loop?.cancelAndJoin()
    }

    private suspend fun <P, R> dispatchRequest(method: RequestType<P, R>, params: P): R =
        if (method == Api.Connect) exchange(method, params) else {
            check(registerDeviceTools || method != DeviceOperations.Tools) { "This client does not register Device tools" }
            val connected = ready ?: throw DisconnectedException()
            val instance = transport?.stream?.value?.stream
            connected.await()
            suspend fun send(): R {
                if (ready !== connected || (transport != null && (transport.connectedStream.value == null ||
                        instance != null && instance != transport.connectedStream.value))) throw DisconnectedException()
                return exchange(method, params)
            }
            if (method == VoiceOperations.Cancel) send() else slots.withPermit { send() }
        }

    private suspend fun <P, R> exchange(method: RequestType<P, R>, params: P): R {
        transport?.let { return it.call(method, params) }
        val ws = session ?: throw DisconnectedException("Not connected")
        val id = ids.incrementAndFetch().toString()
        val deferred = CompletableDeferred<Frame.Response>()
        synchronizedPending { pending[id] = deferred }
        val frame = Frame.Request(id, method.name, ProtocolJson.encodeToJsonElement(method.params, params))
        val response = try {
            ws.send(frame)
            deferred.await()
        } catch (e: CancellationException) {
            if (method == VoiceOperations.Transcribe || method == VoiceOperations.Synthesize) withContext(NonCancellable) {
                withTimeoutOrNull(5_000) {
                    if (session === ws) runCatching {
                        ws.send(Frame.Request("$id:cancel", VoiceOperations.Cancel.name,
                            ProtocolJson.encodeToJsonElement(VoiceOperations.Cancel.params, CancelVoiceParams(id))))
                    }
                }
            }
            throw e
        } finally {
            withContext(NonCancellable) { synchronizedPending { pending.remove(id) } }
        }
        if (!response.ok) {
            val error = response.error ?: WireError(WireErrorCode.Internal, "Request failed")
            if (method == Api.Connect) when (error.code) {
                WireErrorCode.ProtocolMismatch -> throw ProtocolMismatchException(
                    error.data?.let { runCatching { ProtocolJson.decodeFromJsonElement(ProtocolRange.serializer(), it) }.getOrNull() })
                WireErrorCode.Forbidden -> throw AuthException(error.message)
            }
            throw error.toException()
        }
        if (method == Api.Connect) {
            val version = ((response.payload as? JsonObject)?.get("protocolVersion") as? JsonPrimitive)?.intOrNull
            if (version == null || version !in ProtocolVersion.Minimum..ProtocolVersion.Current) throw ProtocolMismatchException()
        }
        return ProtocolJson.decodeFromJsonElement(method.result, response.payload)
    }

    private suspend fun connectTransport(transport: SdkTransport, retry: Boolean): ConnectResult {
        check(loop?.isActive != true) { "Client is already connecting" }
        val first = CompletableDeferred<ConnectResult>()
        var connected = CompletableDeferred<Unit>()
        ready = connected
        var calls = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val seen = LinkedHashSet<String>()
        val job = scope.launch {
            try {
                token?.let { transport.replaceCredential(it) }
                lateinit var result: ConnectResult
                transport.run(retry = retry, initialize = {
                    val bootstrap = transport.bootstrap(BootstrapParams(device, if (token == null) pairingCode else null, timeZone))
                    token = bootstrap.token.also(onToken)
                    transport.eventFamilies(bootstrap.connection.events.map { it.name }.toSet())
                    val description = bootstrap.connection
                    result = ConnectResult(token = bootstrap.token, serverName = description.serverName,
                        capabilities = description.capabilities, deviceId = description.deviceId, management = description.management,
                        usage = description.usage)
                    lastConnect = result
                }, onEvent = { event -> _events.emit(Frame.Event(event.name, event.payload, 0)) }, onOpened = {
                    if (connected.isCompleted) connected = CompletableDeferred<Unit>().also { ready = it }
                    if (!it.opened.resumed) seen.clear()
                    calls.cancel()
                    calls = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
                    if (registerDeviceTools) transport.call(DeviceOperations.Tools, DeviceToolsParams(deviceTools()))
                    if (uiCatalogs.isNotEmpty()) transport.call(SurfaceOperations.Catalogs, SurfaceCatalogsParams(uiCatalogs))
                    transport.call(DeviceOperations.Presence, PresenceParams(foreground.value, viewing.value.takeIf { foreground.value }))
                    connected.complete(Unit)
                    _state.value = ConnectionState.Connected(result.serverName)
                    first.complete(result)
                }, onDeviceCall = { call ->
                    val received = requireNotNull(transport.opening.value)
                    if (registerDeviceTools && seen.add(call.id)) {
                        if (seen.size > 256) seen.remove(seen.first())
                        calls.launch { answerDeviceCall(transport, received, call) }
                    }
                }, onEnded = { end ->
                    calls.cancel()
                    connected.completeExceptionally(DisconnectedException())
                    connected = CompletableDeferred<Unit>().also { ready = it }
                    val closed = end as? StreamEnd.Closed
                    _state.value = ConnectionState.Disconnected(closed?.error?.message ?: "Connection lost", rejected = closed != null)
                    if (closed != null) first.completeExceptionally(AuthException(closed.error.message))
                })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _state.value = ConnectionState.Disconnected(e.userMessage, rejected = e is AuthException, incompatible = e is ProtocolMismatchException)
                first.completeExceptionally(e)
            }
        }
        job.invokeOnCompletion {
            calls.cancel()
            connected.completeExceptionally(DisconnectedException())
            first.completeExceptionally(DisconnectedException())
            if (ready === connected) ready = null
        }
        loop = job
        try { return first.await() }
        catch (e: CancellationException) { job.cancel(); throw e }
    }

    private suspend fun answerDeviceCall(transport: SdkTransport, received: StreamOpening, call: DeviceCall) {
        withTimeoutOrNull(transport.remaining(call).coerceAtLeast(0)) {
            val answer = try {
                val payload = when (call.operation) {
                    DeviceOperations.Read.name -> ProtocolJson.encodeToJsonElement(DeviceOperations.Read.reply,
                        if (foreground.value) deviceRead(ProtocolJson.decodeFromJsonElement(DeviceOperations.Read.params, call.params))
                        else DeviceToolResult(DeviceToolStatus.Unavailable, message = "Open Kinuvo on this Device"))
                    ComputerOperations.Act.name -> ProtocolJson.encodeToJsonElement(ComputerOperations.Act.reply,
                        computer(ProtocolJson.decodeFromJsonElement(ComputerOperations.Act.params, call.params)))
                    else -> error("Unsupported Device method")
                }
                DeviceCallAnswer(call.generation, result = payload)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { DeviceCallAnswer(call.generation, error = WireError(WireErrorCode.Internal, "Device read failed")) }
            try { transport.answer(call, answer, received) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }

    private suspend fun read(ws: FrameConnection) = coroutineScope {
        try {
            ws.incoming.collect { f ->
                when (f) {
                    is Frame.Response -> synchronizedPending { pending.remove(f.id) }?.complete(f)
                    is Frame.Event -> _events.emit(f)
                    is Frame.Request -> launch {
                        val response = try {
                            when (f.method) {
                                DeviceOperations.Read.name -> {
                                    val p = ProtocolJson.decodeFromJsonElement(DeviceOperations.Read.params, f.params)
                                    // The Server registers this Device before it answers Connect, so a waiting read can arrive first.
                                    if (session === ws) withTimeoutOrNull(CONNECT_ANSWER_WAIT_MILLIS) { _state.first { it !is ConnectionState.Connecting } }
                                    val result = if (foreground.value && _state.value is ConnectionState.Connected && session === ws) deviceRead(p)
                                        else DeviceToolResult(DeviceToolStatus.Unavailable, message = "Open Kinuvo on this Device")
                                    Frame.Response(f.id, true, ProtocolJson.encodeToJsonElement(DeviceOperations.Read.reply, result))
                                }
                                ComputerOperations.Act.name -> {
                                    val result = computer(ProtocolJson.decodeFromJsonElement(ComputerOperations.Act.params, f.params))
                                    Frame.Response(f.id, true, ProtocolJson.encodeToJsonElement(ComputerOperations.Act.reply, result))
                                }
                                else -> error("Unsupported Device method")
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { Frame.Response(f.id, false, error = WireError(WireErrorCode.Internal, "Device read failed")) }
                        try { ws.send(response) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { }
                    }
                }
            }
        } finally { coroutineContext.cancelChildren() }
    }

    private suspend fun failPending() {
        val all = synchronizedPending { pending.values.toList().also { pending.clear() } }
        all.forEach { it.completeExceptionally(DisconnectedException()) }
    }

    private val lock = Mutex()
    private suspend fun <T> synchronizedPending(block: () -> T): T = lock.withLock { block() }
}
