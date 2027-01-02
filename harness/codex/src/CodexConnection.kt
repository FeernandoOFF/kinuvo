package kinuvo.harness.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Line transport under a [CodexConnection]: a process in production, a pipe in tests. */
interface CodexChannel {
    /** The next line, or null at end of input; a line over the size limit throws [CodexProtocolException]. */
    suspend fun readLine(): String?
    suspend fun writeLine(line: String)
    /** The end of the process's stderr, redacted. */
    suspend fun stderrTail(): String
    fun close()
}

/** Answers Codex's approval requests; a throw becomes a JSON-RPC error reply. */
interface CodexRequestHandler {
    suspend fun commandApproval(request: CommandApprovalRequest): ApprovalDecision
    suspend fun fileChangeApproval(request: FileChangeApprovalRequest): ApprovalDecision
    /** Whether to accept [request] with an empty form; anything else is declined. */
    suspend fun mcpElicitation(request: McpElicitationRequest): Boolean
}

class CodexLost(val reason: Reason, val detail: String, val stderrTail: String) {
    enum class Reason { Eof, ProtocolFailure, Closed }

    override fun toString() = "CodexLost($reason: $detail)"
}

class CodexLostException(val lost: CodexLost) : Exception(lost.toString())

class CodexTimeoutException(message: String) : Exception(message)

private const val DEFAULT_MAX_BUFFERED_NOTIFICATIONS = 10_000
private const val DEFAULT_MAX_CONCURRENT_HANDLERS = 64
private const val MAX_STATUS_PAGES = 100
private const val RESOLVED = "serverRequest/resolved"

/** JSON-RPC over a [CodexChannel]: routes responses to their requests, serves the server's requests to a [CodexRequestHandler], and streams notifications. */
class CodexConnection(
    private val channel: CodexChannel,
    private val handler: CodexRequestHandler,
    scope: CoroutineScope,
    private val requestTimeoutMillis: Long = 30_000,
    private val maxConcurrentHandlers: Int = DEFAULT_MAX_CONCURRENT_HANDLERS,
    maxBufferedNotifications: Int = DEFAULT_MAX_BUFFERED_NOTIFICATIONS,
) {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val scope = scope + job
    private val notificationChannel = Channel<CodexNotification>(maxBufferedNotifications)
    private val writeLock = Mutex()
    private val stateLock = Mutex()
    private val pending = mutableMapOf<Long, CompletableDeferred<JsonElement>>()
    private val handlers = mutableMapOf<RpcId, Job>()
    private val lostSignal = CompletableDeferred<CodexLost>()
    private var ending = false
    private var lastId = 0L

    val notifications: Flow<CodexNotification> = notificationChannel.receiveAsFlow()

    /** Completes exactly once, when the connection ends for any reason. */
    val lost: Deferred<CodexLost> get() = lostSignal

    init {
        this.scope.launch(start = CoroutineStart.ATOMIC) { readLoop() }
        this.scope.launch(start = CoroutineStart.ATOMIC) {
            try { lostSignal.await() } finally { lose(CodexLost.Reason.Closed, "Cancelled") }
        }
    }

    /** Sends a request and awaits its result; Codex has no request cancellation, so a timed-out request is only forgotten. */
    suspend fun request(method: String, params: JsonElement? = null, timeoutMillis: Long = requestTimeoutMillis): JsonElement {
        val response = CompletableDeferred<JsonElement>()
        val id = stateLock.withLock { if (ending) null else (++lastId).also { pending[it] = response } }
            ?: throw CodexLostException(lostSignal.await())
        try {
            send(encodeRequest(id, method, params), timeoutMillis)
            return withTimeoutOrNull(timeoutMillis) { response.await() }
                ?: throw CodexTimeoutException("No response to $method within ${timeoutMillis}ms")
        } finally {
            withContext(NonCancellable) { stateLock.withLock { pending.remove(id) } }
        }
    }

    private suspend fun <P, R> call(method: String, params: P, paramsSerializer: KSerializer<P>, result: KSerializer<R>, timeoutMillis: Long = requestTimeoutMillis): R {
        val body = request(method, CodexJson.encodeToJsonElement(paramsSerializer, params), timeoutMillis)
        return try {
            CodexJson.decodeFromJsonElement(result, body)
        } catch (e: SerializationException) {
            throw CodexProtocolException("Unreadable $method response", e)
        }
    }

    /** The `initialize` request, then the `initialized` notification. */
    suspend fun initialize(clientInfo: CodexClientInfo, capabilities: CodexCapabilities = CodexCapabilities(experimentalApi = true, requestAttestation = false)): InitializeResponse {
        val response = call("initialize", InitializeParams(clientInfo, capabilities), InitializeParams.serializer(), InitializeResponse.serializer())
        send(encodeNotification("initialized", JsonObject(emptyMap())), requestTimeoutMillis)
        return response
    }

    suspend fun readAccount() = call("account/read", AccountReadParams(refreshToken = false), AccountReadParams.serializer(), AccountReadResponse.serializer())

    /** The first page of the models this account can use. */
    internal suspend fun listModels(timeoutMillis: Long = requestTimeoutMillis) =
        call("model/list", ModelListParams(), ModelListParams.serializer(), ModelListResponse.serializer(), timeoutMillis).data

    suspend fun readConfig(cwd: String?, timeoutMillis: Long = requestTimeoutMillis) =
        call("config/read", ConfigReadParams(includeLayers = true, cwd = cwd), ConfigReadParams.serializer(), ConfigReadResponse.serializer(), timeoutMillis)

    suspend fun readConfigRequirements(timeoutMillis: Long = requestTimeoutMillis) =
        call("configRequirements/read", JsonObject(emptyMap()), JsonObject.serializer(), ConfigRequirementsResponse.serializer(), timeoutMillis)

    suspend fun listHooks(cwds: List<String>, timeoutMillis: Long = requestTimeoutMillis) =
        call("hooks/list", HooksListParams(cwds), HooksListParams.serializer(), HooksListResponse.serializer(), timeoutMillis)

    /** Every page of the MCP servers, for [threadId] when given. */
    suspend fun listMcpServers(threadId: String? = null, timeoutMillis: Long = requestTimeoutMillis): List<McpServerStatus> {
        val servers = mutableListOf<McpServerStatus>()
        val seen = mutableSetOf<String?>()
        var cursor: String? = null
        while (true) {
            if (!seen.add(cursor) || seen.size > MAX_STATUS_PAGES) throw CodexProtocolException("MCP status paging does not end")
            val page = call("mcpServerStatus/list", McpStatusParams(threadId, cursor), McpStatusParams.serializer(), McpStatusPage.serializer(), timeoutMillis)
            servers += page.data
            cursor = page.nextCursor ?: return servers
        }
    }

    suspend fun startThread(params: ThreadStartParams) = call("thread/start", params, ThreadStartParams.serializer(), ThreadResponse.serializer())

    suspend fun resumeThread(params: ThreadResumeParams) = call("thread/resume", params, ThreadResumeParams.serializer(), ThreadResponse.serializer())

    /** The response only accepts the turn; completion is the `turn/completed` notification. */
    suspend fun startTurn(params: TurnStartParams) = call("turn/start", params, TurnStartParams.serializer(), TurnStartResponse.serializer())

    suspend fun interruptTurn(threadId: String, turnId: String) {
        request("turn/interrupt", CodexJson.encodeToJsonElement(TurnInterruptParams.serializer(), TurnInterruptParams(threadId, turnId)))
    }

    suspend fun close() {
        lose(CodexLost.Reason.Closed, "Closed")
        lostSignal.await()
        job.cancel()
    }

    /** The write runs on the connection's scope so a stalled pipe cannot hold the caller; one stalled past [timeoutMillis] loses the connection, which kills the process and ends the write. */
    private suspend fun send(line: String, timeoutMillis: Long) {
        val write = scope.async { writeLock.withLock { channel.writeLine(line) } }
        val written = try {
            withTimeoutOrNull(timeoutMillis) { write.await(); true }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw CodexLostException(lostSignal.await())
        } catch (e: Exception) {
            lose(CodexLost.Reason.ProtocolFailure, "Write failed: ${e.message}")
            throw CodexLostException(lostSignal.await())
        }
        if (written == null) {
            lose(CodexLost.Reason.ProtocolFailure, "Write stalled for ${timeoutMillis}ms")
            throw CodexLostException(lostSignal.await())
        }
    }

    private suspend fun readLoop() {
        try {
            while (true) {
                val line = channel.readLine() ?: return lose(CodexLost.Reason.Eof, "End of output")
                if (line.isNotBlank()) dispatch(decodeFrame(line))
            }
        } catch (e: CancellationException) {
            lose(CodexLost.Reason.Closed, "Cancelled")
            throw e
        } catch (e: CodexProtocolException) {
            lose(CodexLost.Reason.ProtocolFailure, e.message ?: "Protocol failure")
        } catch (e: Exception) {
            lose(CodexLost.Reason.ProtocolFailure, "Read failed: ${e.message}")
        }
    }

    private suspend fun dispatch(frame: IncomingFrame) {
        when (frame) {
            IncomingFrame.Ignored -> Unit
            is IncomingFrame.Response -> {
                val id = (frame.id as? RpcId.Num)?.value ?: return
                val waiting = stateLock.withLock { pending.remove(id) }
                frame.result.fold({ waiting?.complete(it) }, { waiting?.completeExceptionally(it) })
            }
            is IncomingFrame.Notification -> notify(frame)
            is IncomingFrame.Request -> serve(frame)
        }
    }

    private suspend fun notify(frame: IncomingFrame.Notification) {
        if (frame.method == RESOLVED) {
            val resolved = try {
                CodexJson.decodeFromJsonElement(ResolvedNotification.serializer(), frame.params ?: JsonObject(emptyMap()))
            } catch (e: SerializationException) {
                throw CodexProtocolException("Unreadable $RESOLVED", e)
            }
            RpcId.from(resolved.requestId)?.let { id -> stateLock.withLock { handlers[id] }?.cancel() }
            return
        }
        val notification = decodeNotification(frame.method, frame.params) ?: return
        val sent = notificationChannel.trySend(notification)
        if (sent.isFailure && !sent.isClosed) lose(CodexLost.Reason.ProtocolFailure, "Notification buffer overflowed")
    }

    private suspend fun serve(frame: IncomingFrame.Request) {
        val request = decodeServerRequest(frame.method, frame.params)
        val id = frame.id
        val handling = scope.launch(start = CoroutineStart.LAZY) {
            try {
                answer(id, request)
            } finally {
                withContext(NonCancellable) { stateLock.withLock { handlers.remove(id) } }
            }
        }
        val admitted = stateLock.withLock { (handlers.size < maxConcurrentHandlers && id !in handlers).also { if (it) handlers[id] = handling } }
        if (admitted) handling.start() else {
            handling.cancel()
            lose(CodexLost.Reason.ProtocolFailure, "Too many concurrent or duplicate requests")
        }
    }

    private suspend fun answer(id: RpcId, request: CodexServerRequest) {
        val line = try {
            fun decided(decision: ApprovalDecision) = buildJsonObject { put("decision", decision.wire) }
            val result = when (request) {
                is CodexServerRequest.CommandApproval -> decided(handler.commandApproval(request.value))
                is CodexServerRequest.FileChangeApproval ->
                    decided(if (request.value.grantRoot != null) ApprovalDecision.Decline else handler.fileChangeApproval(request.value))
                is CodexServerRequest.McpElicitation -> buildJsonObject {
                    val accepted = handler.mcpElicitation(request.value)
                    put("action", if (accepted) "accept" else "decline")
                    if (accepted) put("content", JsonObject(emptyMap()))
                }
                is CodexServerRequest.Unsupported -> throw CodexRpcError(METHOD_NOT_FOUND, "Unsupported request '${request.method}'")
            }
            encodeResult(id, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CodexRpcError) {
            encodeError(id, e.code, e.message ?: "Request failed")
        } catch (e: Exception) {
            encodeError(id, INTERNAL_ERROR, e.message ?: "Handler failed")
        }
        runCatching { send(line, requestTimeoutMillis) }
    }

    /** The first caller claims the reason before the channel is closed, so the end of output a close causes is never taken for a loss. */
    private suspend fun lose(reason: CodexLost.Reason, detail: String) = withContext(NonCancellable) {
        if (!stateLock.withLock { (!ending).also { ending = true } }) return@withContext
        runCatching { channel.close() }
        val signal = CodexLost(reason, detail, runCatching { channel.stderrTail() }.getOrDefault(""))
        val (waiting, running) = stateLock.withLock {
            lostSignal.complete(signal)
            pending.values.toList().also { pending.clear() } to handlers.values.toList()
        }
        val failure = CodexLostException(signal)
        waiting.forEach { it.completeExceptionally(failure) }
        running.forEach { it.cancel() }
        notificationChannel.close()
        job.complete()
    }
}
