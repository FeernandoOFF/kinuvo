package kinuvo.client

import kinuvo.protocol.operation.Event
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
import kinuvo.protocol.runtime.ServerEvent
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
     * when the Server and this Device have different catalog majors; it retries every [IncompatibleRetry] in case one updates.
     */
    data class Disconnected(val reason: String, val rejected: Boolean = false, val incompatible: Boolean = false) : ConnectionState
}

/** Reconnect attempts back off exponentially from half a second. */
internal val ReconnectBackoff = Schedule.exponential<Unit>(500.milliseconds)

/** How long to wait before retrying a Server that has a catalog major different from this Device's. */
internal val IncompatibleRetry = 1.minutes

/** The wait before the next reconnect attempt: [scheduled] capped at ten seconds, then cut by up to half so Devices don't reconnect in step. */
internal fun reconnectWait(scheduled: Duration, random: Random = Random): Duration = minOf(scheduled, 10.seconds) * random.nextDouble(0.5, 1.0)

/** Thrown when the Server refuses the token or pairing code; retrying won't help. */
class AuthException(message: String) : Exception(message)

/** The Server and this Device have different catalog majors; [server] is the Server's catalog major, when it says. */
class ProtocolMismatchException(val server: Int? = null) : Exception(when {
    server != null && server < CatalogVersion.Current -> "This Server is too old for this app. Update the Server."
    server != null && server > CatalogVersion.Current -> "This app is too old for this Server. Update the app."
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
    private val _events = MutableSharedFlow<ServerEvent>(extraBufferCapacity = 1024)
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    @Volatile private var ready: CompletableDeferred<Unit>? = null
    private val connectedGeneration = MutableStateFlow(0L)
    private var deviceCaller = true
    var token: String? = token; private set
    private var loop: Job? = null

    fun reconnectNow() { if (state.value !is ConnectionState.Connected) transport.reconnectNow() }
    val foreground: StateFlow<Boolean>
        field = MutableStateFlow(true)
    private val viewing = MutableStateFlow<SessionId?>(null)
    private val presence = Mutex()
    /** Keeps within the Server's limit, leaving one for a voice cancel sent while its request is still open. */
    private val slots = Semaphore(MAX_CONCURRENT_REQUESTS - 1)

    val state: StateFlow<ConnectionState> = _state
    val events: SharedFlow<ServerEvent> = _events
    val streamOpenings get() = transport.opening

    fun servesView(name: String): Boolean = transport.catalog.value?.operations?.any { it.name == name } == true
    /** What the Server serves this Device, and what it may call; null while not connected. */
    val catalog: StateFlow<ConnectionDescription?> get() = transport.catalog

    suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S): WatchedView<S> =
        transport.watch(view, params, apply)
    suspend fun <P, S, D> observe(view: View<P, S, D, *>, params: P, apply: (S, D) -> S, observe: (ViewChange<S, D>) -> Unit): WatchedView<S> =
        transport.watch(view, params, apply, observe)
    var lastConnect: ConnectionDescription? = null; private set

    /** Replaces this Device's credential while keeping its identity. */
    suspend fun rotateToken() {
        val previous = connectedGeneration.value.takeIf { transport.connectedStream.value != null }
        token = transport.rotateToken().also(onToken)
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
    suspend fun connect(retry: Boolean = false): ConnectionDescription {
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

    fun <T> events(type: Event<T>): Flow<T> =
        _events.filter { it.name == type.name }.map { ProtocolJson.decodeFromJsonElement(type.payload, it.payload) }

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

    private suspend fun <P, R> dispatchRequest(method: RequestType<P, R>, params: P): R {
        check(registerDeviceTools || method != DeviceOperations.Tools) { "This client does not register Device tools" }
        val connected = ready ?: throw DisconnectedException()
        val instance = transport.stream.value?.stream
        connected.await()
        suspend fun send(): R {
            // The stream reopens to register new views: that's no lost connection, so the request waits for it.
            combine(transport.connectedStream, state, connectedGeneration) { stream, _, generation -> stream != null || ready !== connected || generation < 0 }.first { it }
            val current = ready
            if (transport.connectedStream.value == null || instance != null && instance != transport.connectedStream.value ||
                current !== connected && instance == null) throw DisconnectedException()
            current?.await()
            return exchange(method, params)
        }
        return if (method == VoiceOperations.Cancel) send() else slots.withPermit { send() }
    }

    private suspend fun <P, R> exchange(method: RequestType<P, R>, params: P): R = transport.call(method, params)

    private suspend fun connectTransport(transport: SdkTransport, retry: Boolean): ConnectionDescription {
        check(loop?.isActive != true) { "Client is already connecting" }
        val first = CompletableDeferred<ConnectionDescription>()
        connectedGeneration.value = 0
        var connected = CompletableDeferred<Unit>()
        ready = connected
        var calls = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val seen = LinkedHashSet<String>()
        val job = scope.launch {
            try {
                token?.let { transport.replaceCredential(it) }
                lateinit var result: ConnectionDescription
                transport.run(retry = retry, initialize = {
                    val bootstrap = transport.bootstrap(BootstrapParams(device, if (token == null) pairingCode else null, timeZone))
                    token = bootstrap.token.also(onToken)
                    transport.eventFamilies(bootstrap.connection.events.map { it.name }.toSet())
                    val description = bootstrap.connection
                    deviceCaller = Capability.Link !in description.granted
                    result = description
                    lastConnect = result
                }, onEvent = { event -> _events.emit(event) }, onOpened = {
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
