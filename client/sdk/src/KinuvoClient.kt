package kinuvo.client

import kinuvo.sources.Sources
import kinuvo.sources.system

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
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.DeviceCall
import kinuvo.protocol.device.*
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.surface.*
import kinuvo.protocol.surface.SurfaceOperations
import kinuvo.protocol.voice.*
import kotlin.concurrent.Volatile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock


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

/** A request that failed because the connection is down; the client retries on its own. */
class DisconnectedException(message: String = "Disconnected") : IllegalStateException(message)

/**
 * A connection to a Kinuvo server: typed request/response calls plus server events.
 * Reconnects automatically with the token received on the first successful connect.
 */
class KinuvoClient(
    url: String,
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
    /** Lets a public Server be reached over plain HTTP, e.g. a linked Server without TLS. */
    allowCleartext: Boolean = false,
    dispatcher: CoroutineDispatcher = Sources.system().dispatchers.default,
    /** False for a temporary connection that must leave the Device's tool registration to the foreground one. */
    private val registerDeviceTools: Boolean = true,
    transport: SdkTransport? = null,
) {
    private val transport = transport ?: httpTransport(url, token.orEmpty(), allowCleartext = allowCleartext, backgroundScoped = !registerDeviceTools)
    private val backgroundLease = if (registerDeviceTools) null else this.transport.acquireConnectionLease()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val _events = MutableSharedFlow<Frame.Event>(extraBufferCapacity = 1024)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    @Volatile private var ready: CompletableDeferred<Unit>? = null
    private val connectedGeneration = MutableStateFlow(0L)
    private var deviceCaller = true
    private var token: String? = token
    private var loop: Job? = null

    fun reconnectNow() { if (state.value !is ConnectionState.Connected) transport.reconnectNow() }
    val foreground: StateFlow<Boolean>
        field = MutableStateFlow(true)
    private val viewing = MutableStateFlow<SessionId?>(null)
    private val presence = Mutex()
    /** Keeps within the Server's limit, leaving one for a voice cancel sent while its request is still open. */
    private val slots = Semaphore(MAX_CONCURRENT_REQUESTS - 1)

    val state: StateFlow<ConnectionState> = _state
    val events: SharedFlow<Frame.Event> = _events
    val streamOpenings get() = transport.opening

    fun servesView(name: String): Boolean = transport.catalog.value?.operations?.any { it.name == name } == true
    /** What the Server serves this Device, and what it may call; null while not connected. */
    val catalog: StateFlow<ConnectionDescription?> get() = transport.catalog

    suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S): WatchedView<S> =
        transport.watch(view, params, apply)
    var lastConnect: ConnectResult? = null; private set

    /** Replaces this Device's credential while keeping its identity. */
    suspend fun rotateToken() {
        val previous = connectedGeneration.value.takeIf { transport.connectedStream.value != null }
        token = transport.rotateToken().also(onToken)
        lastConnect = lastConnect?.copy(token = requireNotNull(token))
        if (previous != null && connectedGeneration.first { it > previous || it < 0 } < 0) {
            val ended = state.value as? ConnectionState.Disconnected
            if (ended?.rejected == true) throw AuthException(ended.reason)
            throw DisconnectedException()
        }
    }

    /**
     * Connects (pairing on first use) and keeps the connection alive until [close]. Throws [AuthException] on bad credentials,
     * or whatever stopped the first attempt; with [retry], only bad credentials stop it before it first connects.
     */
    suspend fun connect(retry: Boolean = false): ConnectResult {
        return connectTransport(transport, retry)
    }

    suspend fun <P, R> call(method: RequestType<P, R>, params: P): R = dispatchRequest(method, params)

    suspend fun updateDeviceTools() {
        if (registerDeviceTools) call(DeviceOperations.Tools, DeviceToolsParams(deviceTools()))
    }

    /** Whether the app is in the foreground; while it isn't, the Server notifies instead of counting this client as watching. */
    fun setActive(active: Boolean) {
        if (foreground.value == active) return
        foreground.value = active
        transport.setActive(active)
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

    private suspend fun sendPresence() = presence.withLock { if (deviceCaller) dispatchRequest(DeviceOperations.Presence, PresenceParams(foreground.value, viewing.value.takeIf { foreground.value })) }

    fun <T> events(type: EventStream<T>): Flow<T> =
        _events.filter { it.event == type.name }.map { ProtocolJson.decodeFromJsonElement(type.payload, it.payload) }

    fun acquireConnectionLease(): ConnectionLease = transport.acquireConnectionLease()

    fun close() {
        token = null
        lastConnect = null
        backgroundLease?.close()
        transport.close()
        loop?.cancel()
        scope.cancel()
    }

    suspend fun dispose() {
        close()
        transport.dispose()
        loop?.cancelAndJoin()
    }

    private suspend fun <P, R> dispatchRequest(method: RequestType<P, R>, params: P): R =
        if (method == Api.Connect) exchange(method, params) else {
            check(registerDeviceTools || method != DeviceOperations.Tools) { "This client does not register Device tools" }
            val connected = ready ?: throw DisconnectedException()
            val instance = transport.stream.value?.stream
            connected.await()
            suspend fun send(): R {
                if (ready !== connected || transport.connectedStream.value == null ||
                        instance != null && instance != transport.connectedStream.value) throw DisconnectedException()
                return exchange(method, params)
            }
            if (method == VoiceOperations.Cancel) send() else slots.withPermit { send() }
        }

    private suspend fun <P, R> exchange(method: RequestType<P, R>, params: P): R = transport.call(method, params)

    private suspend fun connectTransport(transport: SdkTransport, retry: Boolean): ConnectResult {
        check(loop?.isActive != true) { "Client is already connecting" }
        val first = CompletableDeferred<ConnectResult>()
        connectedGeneration.value = 0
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
                    deviceCaller = Capability.Link !in description.granted
                    result = ConnectResult(token = bootstrap.token, serverName = description.serverName,
                        capabilities = description.capabilities, deviceId = description.deviceId, management = description.management,
                        usage = description.usage)
                    lastConnect = result
                }, onEvent = { event -> _events.emit(Frame.Event(event.name, event.payload, 0)) }, onOpened = {
                    if (connected.isCompleted) connected = CompletableDeferred<Unit>().also { ready = it }
                    if (!it.opened.resumed) seen.clear()
                    calls.cancel()
                    calls = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
                    if (deviceCaller && registerDeviceTools) transport.call(DeviceOperations.Tools, DeviceToolsParams(deviceTools()))
                    if (deviceCaller && uiCatalogs.isNotEmpty()) transport.call(SurfaceOperations.Catalogs, SurfaceCatalogsParams(uiCatalogs))
                    if (deviceCaller) transport.call(DeviceOperations.Presence, PresenceParams(foreground.value, viewing.value.takeIf { foreground.value }))
                    connected.complete(Unit)
                    _state.value = ConnectionState.Connected(result.serverName)
                    connectedGeneration.value = it.generation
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
                    val incompatible = end as? StreamEnd.Incompatible
                    _state.value = ConnectionState.Disconnected(incompatible?.reason ?: closed?.error?.message ?: "Connection lost", rejected = closed != null, incompatible = incompatible != null)
                    if (closed != null) first.completeExceptionally(AuthException(closed.error.message))
                })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _state.value = ConnectionState.Disconnected(e.userMessage, rejected = e is AuthException, incompatible = e is ProtocolMismatchException)
                first.completeExceptionally(e)
            }
        }
        job.invokeOnCompletion {
            connectedGeneration.value = -1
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

}
