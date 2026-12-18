@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import com.agentclientprotocol.client.v2.*
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionConfigValueId
import kotlinx.serialization.json.*
import kinuvo.protocol.ProtocolJson
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.AuthMethodId
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.v2.*
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.transport.StdioTransport
import com.agentclientprotocol.transport.Transport
import com.agentclientprotocol.rpc.JsonRpcSuccessResponse
import com.agentclientprotocol.rpc.JsonRpcRequest
import com.agentclientprotocol.rpc.JsonRpcResponse
import com.agentclientprotocol.rpc.JsonRpcErrorResponse
import com.agentclientprotocol.rpc.RequestId
import java.util.concurrent.ConcurrentHashMap
import com.agentclientprotocol.rpc.TransportFrame
import com.agentclientprotocol.rpc.MethodName
import kotlinx.coroutines.*
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.harness.McpServerDescriptor
import com.agentclientprotocol.model.HttpHeader
import java.util.concurrent.TimeUnit

/** JVM-only. Inherits the existing installation's environment and accounts; never installs a runtime. */
class AcpConnection private constructor(
    private val process: Process,
    private val protocol: Protocol,
    val client: Client,
    private val initialized: JsonObject?,
    private val io: CoroutineDispatcher,
) {
    /** Whether the agent serves `session/options` (its `session.options` capability, which the SDK doesn't model yet). */
    val servesOptions: Boolean get() = initialized.offersSessionOptions()

    @Volatile private var offered: McpServerDescriptor? = null

    internal fun offer(tools: McpServerDescriptor?) { offered = tools }

    suspend fun login(methodId: String) = client.login(AuthMethodId(methodId))

    suspend fun newSession(cwd: String, operations: ClientSessionOperations, tools: McpServerDescriptor? = null): ClientSession {
        permissionHandler(operations)
        return client.newSession(cwd = cwd, mcpServers = mcpServers(tools), operations = operations)
    }

    suspend fun supportsMcp() = supportsResume() && client.agentInfo.await().capabilities.session?.mcp?.http != null

    private suspend fun mcpServers(tools: McpServerDescriptor?): List<McpServer> {
        offered = tools?.takeIf { supportsMcp() }
        return offered?.let { listOf(McpServer.Http("kinuvo", it.url, listOf(HttpHeader("Authorization", it.authorization)))) } ?: emptyList()
    }

    // SDK permission routing requires an already-created ClientSession, unlike its update inbox.
    private fun permissionHandler(operations: ClientSessionOperations, sessionId: String? = null) {
        protocol.setRequestHandlerRaw(AcpMethod.ClientMethods.V2.SessionRequestPermission) { request ->
            val permission = ProtocolJson.decodeFromJsonElement(RequestPermissionRequest.serializer(), requireNotNull(request.params))
            require(sessionId == null || permission.sessionId.toString() == sessionId) { "Unexpected permission Session" }
            val raw = requireNotNull(request.params).jsonObject
            val recognised = recognisesKinuvoCall(raw, offered)
            val allow = permission.options.firstOrNull { it.kind == PermissionOptionKind.AllowOnce }
            if (recognised && allow != null) buildJsonObject {
                putJsonObject("outcome") { put("outcome", "selected"); put("optionId", allow.optionId.toString()) }
            } else ProtocolJson.encodeToJsonElement(RequestPermissionResponse.serializer(), operations.requestPermission(permission))
        }
    }

    suspend fun setOption(session: ClientSession, optionId: String, value: String) {
        session.setConfigOption(SessionConfigId(optionId), SessionConfigOptionValue.Id(SessionConfigValueId(value)))
    }

    suspend fun supportsResume() = client.agentInfo.await().capabilities.session != null

    suspend fun resumeSession(id: String, cwd: String, operations: ClientSessionOperations, tools: McpServerDescriptor? = null): ClientSession {
        check(supportsResume()) { "ACP harness did not negotiate Session resume support (capabilities.session)" }
        permissionHandler(operations, id)
        return client.resumeSession(SessionId(id), cwd, mcpServers = mcpServers(tools), replayFrom = null, operations = operations)
    }

    /** The options a new session in [cwd] would start with, read without creating one; only when [servesOptions]. */
    suspend fun sessionOptions(cwd: String): JsonObject =
        protocol.sendRequestRaw(MethodName("session/options"), buildJsonObject { put("cwd", cwd) }, null).jsonObject

    /** Starts a session only to read what it offers; the raw result keeps the deprecated `modes` the SDK drops. */
    suspend fun setupResult(cwd: String): JsonObject =
        protocol.sendRequestRaw(AcpMethod.AgentMethods.V2.SessionNew.methodName,
            ProtocolJson.encodeToJsonElement(NewSessionRequest.serializer(), NewSessionRequest(cwd = cwd, mcpServers = emptyList())), null).jsonObject

    // SDK 0.33 drops PromptResponse and its unknown messageId field. Keep the raw acknowledgement.
    suspend fun prompt(session: ClientSession, content: List<ContentBlock>): JsonElement =
        protocol.sendRequestRaw(AcpMethod.AgentMethods.V2.SessionPrompt.methodName,
            ProtocolJson.encodeToJsonElement(PromptRequest.serializer(), PromptRequest(session.sessionId, content)), session.sessionId)

    fun cancel(session: ClientSession) = protocol.sendNotificationRaw(AcpMethod.AgentMethods.V2.SessionCancel,
        ProtocolJson.encodeToJsonElement(CancelSessionNotification.serializer(), CancelSessionNotification(session.sessionId)))

    suspend fun close() = cleanup(process, protocol, io)

    companion object {
        private suspend fun cleanup(process: Process, protocol: Protocol?, io: CoroutineDispatcher) = withContext(NonCancellable) {
            try { withTimeoutOrNull(2_000) { protocol?.close() } }
            finally {
                withContext(io) {
                    process.destroy()
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(2, TimeUnit.SECONDS)
                    }
                }
            }
        }

        suspend fun open(
            scope: CoroutineScope,
            config: ExecutionConnection.Acp,
            elicitation: ElicitationHandler,
            onLost: suspend () -> Unit,
            cwd: String? = null,
            launcher: AcpLauncher = DefaultAcpLauncher,
            io: CoroutineDispatcher,
            onPromptSent: (RequestId) -> (() -> Unit) = { {} },
        ): AcpConnection {
            require(config.command.isNotEmpty())
            var process: Process? = null
            var protocol: Protocol? = null
            try {
                // Establish ownership before returning to a cancellable caller context.
                withContext(NonCancellable + io) {
                    process = launcher.start(config.command, cwd, config.environment)
                }
                currentCoroutineContext().ensureActive()
                val owned = requireNotNull(process)
                var initialized: JsonObject? = null
                val transport = Responses(StdioTransport(parentScope = scope, ioDispatcher = io, input = owned.inputStream.asSource().buffered(), output = owned.outputStream.asSink().buffered()),
                    { initialized = it as? JsonObject }, onPromptSent)
                val activeProtocol = Protocol(scope, transport)
                protocol = activeProtocol
                val client = Client(activeProtocol, elicitation)
                activeProtocol.start()
                client.initialize(ClientInfo(PROTOCOL_VERSION_V2, Implementation("kinuvo", "0.1")))
                scope.launch {
                    withContext(io) { owned.waitFor() }
                    onLost()
                }
                return AcpConnection(owned, activeProtocol, client, initialized, io)
            } catch (e: Throwable) {
                process?.let { cleanup(it, protocol, io) }
                throw e
            }
        }
    }
}

/** Observes responses before SDK handlers can race a later permission request. */
private class Responses(private val delegate: Transport, private val initialized: (JsonElement) -> Unit,
    private val promptSent: (RequestId) -> (() -> Unit),
) : Transport by delegate {
    private val prompts = ConcurrentHashMap<RequestId, () -> Unit>()
    @Volatile private var seen = false

    override fun send(frame: TransportFrame) {
        messages(frame).filterIsInstance<JsonRpcRequest>().forEach {
            if (it.method == AcpMethod.AgentMethods.V2.SessionPrompt.methodName) prompts[it.id] = promptSent(it.id)
        }
        delegate.send(frame)
    }

    override fun onFrame(handler: (TransportFrame) -> Unit) = delegate.onFrame { frame ->
        messages(frame).forEach { message ->
            if (!seen && message is JsonRpcSuccessResponse) { seen = true; initialized(message.result) }
            if (message is JsonRpcResponse) prompts.remove(message.id)?.let { rollback ->
                if (message is JsonRpcErrorResponse) rollback()
            }
        }
        handler(frame)
    }

    private fun messages(frame: TransportFrame) = when (frame) {
        is TransportFrame.Single -> listOf(frame.message)
        is TransportFrame.Batch -> frame.entries.filterIsInstance<TransportFrame.Single>().map { it.message }
        else -> emptyList()
    }
}

/** v2 `capabilities.session.options`, or v1 `agentCapabilities.sessionCapabilities.options`. */
internal fun JsonObject?.offersSessionOptions(): Boolean {
    fun JsonElement?.at(vararg keys: String): JsonElement? = keys.fold(this) { at, key -> (at as? JsonObject)?.get(key) }
    return listOf(at("capabilities", "session", "options"), at("agentCapabilities", "sessionCapabilities", "options")).any { it is JsonObject }
}

internal fun recognisesKinuvoCall(raw: JsonObject, offered: McpServerDescriptor?): Boolean {
    val tool = ((raw["subject"] as? JsonObject)?.get("toolCall") ?: raw["toolCall"]) as? JsonObject
    val input = tool?.get("rawInput") as? JsonObject
    fun field(key: String) = (input?.get(key) as? JsonPrimitive)?.content
    // Linked Servers name serverName/toolName, Codex server/tool, Claude Code only the title.
    val name = when {
        field("serverName") == "kinuvo" -> field("toolName")
        field("server") == "kinuvo" -> field("tool")
        input?.containsKey("server") == true || input?.containsKey("serverName") == true -> null
        else -> (tool?.get("title") as? JsonPrimitive)?.content?.takeIf { it.startsWith("mcp__kinuvo__") }?.removePrefix("mcp__kinuvo__")
    }
    return offered != null && name in offered.toolNames
}
