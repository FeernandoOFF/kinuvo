package kinuvo.harness.claudecode

import kinuvo.harness.McpServerDescriptor
import kotlinx.coroutines.CancellationException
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

/** Line transport under a [ClaudeCodeConnection]: a process in production, a pipe in tests. */
interface ClaudeCodeChannel {
    /** The next line, or null at end of input; a line over the size limit throws [ClaudeCodeProtocolException]. */
    suspend fun readLine(): String?
    suspend fun writeLine(line: String)
    suspend fun stderrTail(): String
    fun close()
}

/** Answers the CLI's control requests; a throw becomes an error reply, which the hook `onFailure: block` turns into a block. */
interface ClaudeCodeRequestHandler {
    suspend fun hookCallback(request: IncomingRequest.HookCallback): JsonObject
    suspend fun canUseTool(request: IncomingRequest.CanUseTool): JsonObject
    /** The JSON-RPC reply, sent back under `mcp_response`. */
    suspend fun mcpMessage(request: IncomingRequest.McpMessage): JsonObject
}

class ClaudeCodeLost(val reason: Reason, val detail: String, val stderrTail: String) {
    enum class Reason { Eof, ProtocolFailure, Closed }

    override fun toString() = "ClaudeCodeLost($reason: $detail)"
}

class ClaudeCodeLostException(val lost: ClaudeCodeLost) : Exception(lost.toString())

class ClaudeCodeTimeoutException(message: String) : Exception(message)

class ClaudeCodeInitializeRefused(message: String) : Exception(message)

/** The CLI did not take the Kinuvo MCP server as supplied; [mayBeApplied] says whether any of it may have been. */
class ClaudeCodeMcpRefused(message: String, val mayBeApplied: Boolean) : Exception(message)

internal const val KINUVO_MCP = "kinuvo"
private const val DYNAMIC_SOURCE = "dynamic"

private const val SUPPORTED_LINE = "2.1."
private const val FIRST_PATCH = 341
internal const val SUPPORTED_CLAUDE_CODE = "$SUPPORTED_LINE$FIRST_PATCH or a later 2.1 version"

/** The CLI updates itself often, so later patches are accepted; the handshake refuses one whose hooks, settings or MCP servers differ. */
internal fun isSupportedClaudeCodeVersion(version: String) =
    version.startsWith(SUPPORTED_LINE) && (version.removePrefix(SUPPORTED_LINE).toIntOrNull() ?: 0) >= FIRST_PATCH

private const val DEFAULT_MAX_BUFFERED_OUTPUTS = 10_000
private const val DEFAULT_MAX_CONCURRENT_HANDLERS = 64

class ClaudeCodeConnection(
    private val channel: ClaudeCodeChannel,
    private val handler: ClaudeCodeRequestHandler,
    scope: CoroutineScope,
    private val requestTimeoutMillis: Long = 30_000,
    private val newId: () -> String = { Uuid.random().toString() },
    private val maxConcurrentHandlers: Int = DEFAULT_MAX_CONCURRENT_HANDLERS,
    maxBufferedOutputs: Int = DEFAULT_MAX_BUFFERED_OUTPUTS,
) {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val scope = scope + job
    private val outputs = Channel<OutputMessage>(maxBufferedOutputs)
    private val writeLock = Mutex()
    internal val stateLock = Mutex()
    private val pending = mutableMapOf<String, CompletableDeferred<JsonObject>>()
    private val handlers = mutableMapOf<String, Job>()
    private val lostSignal = CompletableDeferred<ClaudeCodeLost>()
    private var ending = false

    val messages: Flow<OutputMessage> = outputs.receiveAsFlow()

    /** Completes exactly once, when the connection ends for any reason. */
    val lost: Deferred<ClaudeCodeLost> get() = lostSignal

    init {
        this.scope.launch(start = CoroutineStart.ATOMIC) { readLoop() }
        this.scope.launch(start = CoroutineStart.ATOMIC) {
            try { lostSignal.await() } finally { lose(ClaudeCodeLost.Reason.Closed, "Cancelled") }
        }
    }

    suspend fun request(payload: ClaudeCodeRequest, timeoutMillis: Long = requestTimeoutMillis): JsonObject {
        val id = newId()
        val response = CompletableDeferred<JsonObject>()
        val accepted = stateLock.withLock { if (ending) false else { pending[id] = response; true } }
        if (!accepted) throw ClaudeCodeLostException(lostSignal.await())
        try {
            return withTimeoutOrNull(timeoutMillis) {
                send(encodeRequest(id, payload))
                response.await()
            } ?: run {
                cancelRemote(id)
                throw ClaudeCodeTimeoutException("No response to ${payload::class.simpleName} within ${timeoutMillis}ms")
            }
        } catch (e: CancellationException) {
            cancelRemote(id)
            throw e
        } finally {
            withContext(NonCancellable) { stateLock.withLock { pending.remove(id) } }
        }
    }

    /** Fails closed unless the CLI confirms it applied the hooks and honors their `onFailure`. */
    suspend fun initialize(hooks: Map<String, List<HookMatcher>>?, sdkMcpServers: List<String>? = null): InitializeResponse {
        val body = request(ClaudeCodeRequest.Initialize(hooks, sdkMcpServers))
        val response = try {
            ClaudeCodeJson.decodeFromJsonElement(InitializeResponse.serializer(), body)
        } catch (e: SerializationException) {
            refuse("Unreadable initialize response")
        }
        if (response.hooksApplied != true) refuse("Claude Code did not confirm the hooks were applied")
        if (response.hookOnFailureSupported != true) refuse("Claude Code does not honor hook onFailure")
        if (response.claudeCodeVersion?.let(::isSupportedClaudeCodeVersion) != true) refuse("Claude Code ${response.claudeCodeVersion} is not supported. Use $SUPPORTED_CLAUDE_CODE")
        if (response.currentPermissionMode != ClaudeCodePermissionMode.Default.wire) refuse("Claude Code is not in default permission mode")
        val work = response.workInFlight
        if (response.sessionState != "idle" || work == null || work.busy || work.backgroundTasks != 0 || work.sessionCrons != 0) refuse("Claude Code is not idle")
        return response
    }

    /** Fails closed unless the CLI lists no hooks (the host's callback-only registrations are never listed) and nothing can add or disable one. */
    suspend fun verifyHooks() {
        val listing = try {
            ClaudeCodeJson.decodeFromJsonElement(HooksListing.serializer(), request(ClaudeCodeRequest.GetHooksListing))
        } catch (e: SerializationException) {
            refuse("Unreadable hooks listing")
        }
        val policy = listing.policy
        if (policy.disabledByPolicy || policy.managedOnly || policy.pluginOnly || policy.allDisabled || policy.policyHookCount != 0 || policy.policyUnreadable == true) refuse("Managed hook policy is in effect")
        if ((listing.safeMode != null && listing.safeMode != JsonNull) || (listing.bareMode != null && listing.bareMode != JsonNull) || listing.errors.isNotEmpty()) refuse("Hooks are not as registered")
        if (listing.hooks.isNotEmpty() || listing.events.isNotEmpty()) refuse("Unexpected hooks are active")
    }

    /** Fails closed unless the settings the CLI serves are exactly the reviewed managed ones; see [settingsRefusal]. */
    suspend fun verifySettings() {
        val settings = try {
            ClaudeCodeJson.decodeFromJsonElement(SettingsResponse.serializer(), request(ClaudeCodeRequest.GetSettings))
        } catch (e: SerializationException) {
            refuse("Unreadable settings")
        }
        settingsRefusal(settings)?.let { refuse(it) }
    }

    /** Replaces the dynamic MCP servers with the Kinuvo one (or none), then confirms exactly that server is connected; the Authorization is never logged or put in a message. */
    suspend fun replaceMcp(descriptor: McpServerDescriptor?) {
        val servers = descriptor?.let { mapOf(KINUVO_MCP to ClaudeCodeHttpMcp("http", it.url, mapOf("Authorization" to it.authorization))) }.orEmpty()
        val applied = try {
            ClaudeCodeJson.decodeFromJsonElement(McpSetServersResult.serializer(), request(ClaudeCodeRequest.McpSetServers(servers)))
        } catch (e: ClaudeCodeRequestFailed) {
            throw ClaudeCodeMcpRefused("Claude Code refused the MCP servers", mayBeApplied = false)
        } catch (e: SerializationException) {
            throw ClaudeCodeMcpRefused("Unreadable MCP servers response", mayBeApplied = true)
        }
        if (applied.errors.isNotEmpty()) throw ClaudeCodeMcpRefused("MCP servers failed to connect: ${applied.errors.keys.sorted().joinToString()}", mayBeApplied = true)
        val status = try {
            ClaudeCodeJson.decodeFromJsonElement(McpStatusResponse.serializer(), request(ClaudeCodeRequest.McpStatus)).mcpServers
        } catch (e: ClaudeCodeRequestFailed) {
            throw ClaudeCodeMcpRefused("Claude Code refused the MCP status request", mayBeApplied = true)
        } catch (e: SerializationException) {
            throw ClaudeCodeMcpRefused("Unreadable MCP status", mayBeApplied = true)
        }
        if (!matches(status, descriptor)) throw ClaudeCodeMcpRefused("The MCP servers are not as configured", mayBeApplied = true)
    }

    private fun matches(status: List<ClaudeCodeMcpStatus>, descriptor: McpServerDescriptor?): Boolean {
        if (descriptor == null) return status.isEmpty()
        val server = status.singleOrNull() ?: return false
        val config = server.config
        fun text(key: String) = (config?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        val headers = config?.get("headers") as? JsonObject
        return server.name == KINUVO_MCP && server.status == "connected" && server.source == DYNAMIC_SOURCE &&
            text("type") == "http" && text("url") == descriptor.url &&
            (headers?.get("Authorization") as? JsonPrimitive)?.takeIf { it.isString }?.content == descriptor.authorization
    }

    suspend fun interrupt() { request(ClaudeCodeRequest.Interrupt) }

    suspend fun setPermissionMode(mode: ClaudeCodePermissionMode) { request(ClaudeCodeRequest.SetPermissionMode(mode)) }

    suspend fun setModel(model: String?) { request(ClaudeCodeRequest.SetModel(model)) }

    suspend fun sendUserInput(text: String, sessionId: String, uuid: String = Uuid.random().toString()) {
        send(encodeUserInput(text, sessionId, uuid))
    }

    suspend fun close() {
        lose(ClaudeCodeLost.Reason.Closed, "Closed")
        lostSignal.await()
        job.cancel()
    }

    private suspend fun refuse(reason: String): Nothing {
        lose(ClaudeCodeLost.Reason.ProtocolFailure, reason)
        throw ClaudeCodeInitializeRefused(reason)
    }

    private suspend fun cancelRemote(id: String) = withContext(NonCancellable) {
        if (!stateLock.withLock { ending }) runCatching { send(encodeCancel(id)) }
    }

    private suspend fun send(line: String) {
        try {
            writeLock.withLock { channel.writeLine(line) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lose(ClaudeCodeLost.Reason.ProtocolFailure, "Write failed: ${e.message}")
            throw ClaudeCodeLostException(lostSignal.await())
        }
    }

    private suspend fun readLoop() {
        try {
            while (true) {
                val line = channel.readLine() ?: return lose(ClaudeCodeLost.Reason.Eof, "End of output")
                if (line.isNotBlank()) dispatch(decodeFrame(line))
            }
        } catch (e: CancellationException) {
            lose(ClaudeCodeLost.Reason.Closed, "Cancelled")
            throw e
        } catch (e: ClaudeCodeProtocolException) {
            lose(ClaudeCodeLost.Reason.ProtocolFailure, e.message ?: "Protocol failure")
        } catch (e: Exception) {
            lose(ClaudeCodeLost.Reason.ProtocolFailure, "Read failed: ${e.message}")
        }
    }

    private suspend fun dispatch(frame: IncomingFrame) {
        when (frame) {
            is IncomingFrame.Output -> {
                val sent = outputs.trySend(frame.message)
                if (sent.isFailure && !sent.isClosed) lose(ClaudeCodeLost.Reason.ProtocolFailure, "Output buffer overflowed")
            }
            is IncomingFrame.Unknown -> Unit
            is IncomingFrame.ControlResponse -> {
                val waiting = stateLock.withLock { pending.remove(frame.requestId) }
                frame.result.fold({ waiting?.complete(it) }, { waiting?.completeExceptionally(it) })
            }
            is IncomingFrame.ControlCancel -> stateLock.withLock { handlers[frame.requestId] }?.cancel()
            is IncomingFrame.ControlRequest -> {
                val id = frame.requestId
                val handling = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        answer(id, frame.request)
                    } finally {
                        withContext(NonCancellable) { stateLock.withLock { handlers.remove(id) } }
                    }
                }
                val admitted = stateLock.withLock { (handlers.size < maxConcurrentHandlers).also { if (it) handlers[id] = handling } }
                if (admitted) handling.start() else {
                    handling.cancel()
                    lose(ClaudeCodeLost.Reason.ProtocolFailure, "Too many concurrent requests")
                }
            }
        }
    }

    private suspend fun answer(id: String, request: IncomingRequest) {
        val reply = try {
            encodeSuccess(id, when (request) {
                is IncomingRequest.HookCallback -> handler.hookCallback(request)
                is IncomingRequest.CanUseTool -> handler.canUseTool(request)
                is IncomingRequest.McpMessage -> buildJsonObject { put("mcp_response", handler.mcpMessage(request)) }
                is IncomingRequest.Unsupported -> throw UnsupportedOperationException("Unsupported control request '${request.subtype}': ${request.reason}")
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            encodeError(id, e.message ?: "Handler failed")
        }
        runCatching { send(reply) }
    }

    /** The first caller claims the reason before the channel is closed, so the end of output a close causes is never taken for a loss. */
    private suspend fun lose(reason: ClaudeCodeLost.Reason, detail: String) = withContext(NonCancellable) {
        if (!stateLock.withLock { (!ending).also { ending = true } }) return@withContext
        runCatching { channel.close() }
        val signal = ClaudeCodeLost(reason, detail, runCatching { channel.stderrTail() }.getOrDefault(""))
        val (waiting, running) = stateLock.withLock {
            lostSignal.complete(signal)
            pending.values.toList().also { pending.clear() } to handlers.values.toList()
        }
        val failure = ClaudeCodeLostException(signal)
        waiting.forEach { it.completeExceptionally(failure) }
        running.forEach { it.cancel() }
        outputs.close()
        job.complete()
    }
}
