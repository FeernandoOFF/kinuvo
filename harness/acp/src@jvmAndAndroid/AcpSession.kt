@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import kinuvo.harness.messageText
import kinuvo.protocol.surface.modelText

import com.agentclientprotocol.client.v2.ClientSessionOperations
import com.agentclientprotocol.client.v2.ClientSession
import com.agentclientprotocol.model.v2.*
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.model.v2.SessionUpdate as AcpSessionUpdate
import java.nio.ByteBuffer
import kinuvo.harness.*
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Base64
import kotlin.uuid.Uuid

class AcpSession internal constructor(
    session: ClientSession?,
    private val previous: String?,
    private val cwd: String,
    private val operations: ClientSessionOperations,
    private val connection: AcpConnection,
    private val state: ExecutionState,
    private val broker: ExecutionBroker,
    private val reducer: AcpReducer,
    private val cancelRequests: suspend () -> Unit,
    override val capabilities: ExecutionCapabilities,
    override val acceptsMcp: Boolean = false,
    private val harness: String = "harness",
) : ExecutionSession {
    private val commands = Mutex()
    private val sessions = MutableStateFlow(session)
    private var firstPrompt = previous == null
    private var mcp: McpServerDescriptor? = null
    private val session get() = requireNotNull(sessions.value)
    private val applied = mutableMapOf<String, String>()
    private val refusedSeen = mutableSetOf<Triple<String, String, String>>()
    // What the active native session started with; current is known only for a fresh one.
    private var started = capabilities.options

    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = coroutineScope {
        if (sessions.value == null || input.mcp?.let { acceptsMcp && (it.url != mcp?.url || it.authorization != mcp?.authorization) } == true) {
            val id = sessions.value?.sessionId?.toString() ?: previous
            val next = if (id == null) connection.newSession(cwd, operations, input.mcp)
                else connection.resumeSession(id, cwd, operations, input.mcp)
            mcp = input.mcp
            sessions.value = next
            commands.withLock { applied.clear(); started = next.configOptions.harnessOptions().map { if (id == null) it else it.copy(current = null) } }
            state.reference(next.sessionId.toString())
        }
        if (commands.withLock { (applied.keys - input.options.keys).any { id -> started.firstOrNull { it.id == id }.let { it?.current == null && (it?.category ?: id) == HarnessOptionCategory.MODE } } }) {
            // A mode that can't be reset would leave the harness looser than chosen: start a fresh native session instead.
            val next = try { connection.newSession(cwd, operations, input.mcp) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { throw ExecutionRejected("Couldn't start a new $harness session to reset its mode after the Risk tolerance changed: ${e.message}", e) }
            mcp = input.mcp
            sessions.value = next
            commands.withLock { applied.clear(); started = next.configOptions.harnessOptions(); firstPrompt = true }
            state.reference(next.sessionId.toString())
            state.boundSink().commit(listOf(SessionEntry.Notice("mode-reset:${state.generation}:${Uuid.random()}", "harness_session_restarted",
                "Started a new $harness session: its mode could no longer be reset after the Risk tolerance changed")))
        }
        val refused = commands.withLock {
            // An option no longer chosen goes back to the value the harness started with, when it said.
            val dropped = (applied.keys - input.options.keys).associateWith { id -> started.firstOrNull { it.id == id }?.current }
            applied.keys.removeAll { dropped[it] == null && it in dropped }
            (input.options + dropped.mapNotNull { (id, value) -> value?.let { id to it } }).filter { (option, value) -> applied[option] != value }.mapNotNull { (option, value) ->
                try { connection.setOption(session, option, value); applied[option] = value; null }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { "$option=$value (${e.message})".takeIf { refusedSeen.add(Triple(session.sessionId.toString(), option, value)) } }
            }
        }
        if (refused.isNotEmpty()) state.boundSink().commit(listOf(SessionEntry.Notice("option-refused:${state.generation}:${Uuid.random()}", "harness_option_refused",
            "The harness refused saved options: ${refused.joinToString()}")))
        if (acceptsMcp) connection.offer(input.mcp)
        val content = input.content(capabilities)
        val response = commands.withLock {
            reducer.submitted()
            val initial = firstPrompt
            val instructions = input.instructions?.takeIf { initial && it.isNotBlank() }
            firstPrompt = false
            val prompt = if (instructions == null) content else
                listOf(ContentBlock.Text("<kinuvo_context>\n$instructions\n</kinuvo_context>")) + content
            async(start = CoroutineStart.UNDISPATCHED) {
                try { connection.prompt(session, prompt) }
                catch (e: JsonRpcException) {
                    commands.withLock {
                        if (!reducer.rejected()) throw e
                        firstPrompt = initial
                    }
                    throw ExecutionRejected(e.message, e)
                }
            }
        }.await()
        state.accepted()
        ExecutionAcceptance((response as? JsonObject)?.string("messageId"))
    }

    override suspend fun setOption(optionId: String, value: String): Boolean = commands.withLock {
        val active = sessions.value ?: return@withLock false
        if (applied[optionId] == value) return@withLock true
        connection.setOption(active, optionId, value)
        applied[optionId] = value
        true
    }

    override suspend fun cancel() = commands.withLock { sessions.value?.let(connection::cancel); cancelRequests() }

    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {
        check(broker.answer(requestId, answer.toHarnessJson())) { "Request is no longer pending" }
    }

    suspend fun collect() {
        sessions.filterNotNull().collectLatest { active ->
            active.updates.collect { received ->
                reducer.update(ProtocolJson.encodeToJsonElement(AcpSessionUpdate.serializer(), received.update).jsonObject)
            }
        }
    }
}

internal fun ExecutionInput.content(capabilities: ExecutionCapabilities): List<ContentBlock> = buildList {
    if (text.isNotEmpty() || inputs.isNotEmpty()) add(ContentBlock.Text(messageText(action?.modelText(text) ?: text, inputs)))
    require(attachments.size <= MAX_ATTACHMENTS)
    var total = 0
    attachments.forEach { data ->
        val attachment = data.attachment
        require(attachment.mimeType in capabilities.supportedMimeTypes) { "Unsupported attachment type: ${attachment.mimeType}" }
        val bytes = Base64.getDecoder().decode(data.base64)
        require(bytes.size <= MAX_ATTACHMENT_BYTES)
        total += bytes.size
        require(total <= MAX_ATTACHMENT_TOTAL_BYTES)
        if (attachment.mimeType.startsWith("image/")) add(ContentBlock.Image(data.base64, attachment.mimeType))
        else {
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            val block = buildJsonObject {
                put("type", "resource")
                putJsonObject("resource") {
                    put("uri", "kinuvo-attachment:${attachment.id}"); put("mimeType", attachment.mimeType); put("text", text)
                }
            }
            add(ProtocolJson.decodeFromJsonElement(ContentBlock.serializer(), block))
        }
    }
    require(isNotEmpty()) { "Prompt is empty" }
}

internal fun PromptCapabilities?.supportedMimeTypes(): Set<String> = ATTACHMENT_MIME_TYPES.filterTo(mutableSetOf()) {
    (it.startsWith("image/") && this?.image != null) ||
        ((it.startsWith("text/") || it == "application/json") && this?.embeddedContext != null)
}
