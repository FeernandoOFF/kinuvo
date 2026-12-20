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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    private val dispatched: (ExecutionInput) -> Unit = {},
) : ExecutionSession {
    private val commands = Mutex()
    private val submits = Mutex()
    private val sessions = MutableStateFlow(session)
    private var firstPrompt = previous == null
    private var mcp: McpServerDescriptor? = null
    private val session get() = requireNotNull(sessions.value)
    private val applied = mutableMapOf<String, String>()
    private val refusedSeen = mutableSetOf<Triple<String, String, String>>()

    private suspend fun dispatch(input: ExecutionInput, sent: () -> Unit = {}): ExecutionAcceptance = coroutineScope {
        if (sessions.value == null || input.mcp?.let { acceptsMcp && (it.url != mcp?.url || it.authorization != mcp?.authorization) } == true) {
            val id = sessions.value?.sessionId?.toString() ?: previous
            val next = if (id == null) connection.newSession(cwd, operations, input.mcp)
                else connection.resumeSession(id, cwd, operations, input.mcp)
            mcp = input.mcp
            sessions.value = next
            commands.withLock { applied.clear() }
            state.reference(next.sessionId.toString())
        }
        val refused = commands.withLock {
            // An option no longer chosen goes back to the value the harness started with, when it said.
            val dropped = (applied.keys - input.options.keys).associateWith { id -> capabilities.options.firstOrNull { it.id == id }?.current }
            // The Server restarts a native session whose mode can't be reset; never prompt one left in a looser mode.
            if (dropped.any { (id, value) -> value == null && (capabilities.options.firstOrNull { it.id == id }?.category ?: id) == HarnessOptionCategory.MODE }) {
                state.reference(null)
                throw ExecutionRejected("The harness mode can't be reset; resume the Session to start a new harness session")
            }
            applied.keys.removeAll { dropped[it] == null && it in dropped }
            (input.options + dropped.mapNotNull { (id, value) -> value?.let { id to it } }).filter { (option, value) -> applied[option] != value }.mapNotNull { (option, value) ->
                try { connection.setOption(session, option, value); applied[option] = value; null }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if ((capabilities.options.firstOrNull { it.id == option }?.category ?: option) == HarnessOptionCategory.MODE)
                        throw ExecutionRejected("The harness refused its Policy mode", e)
                    "$option=$value (${e.message})".takeIf { refusedSeen.add(Triple(session.sessionId.toString(), option, value)) }
                }
            }
        }
        if (refused.isNotEmpty()) reducer.notice(listOf(SessionEntry.Notice("option-refused:${state.generation}:${Uuid.random()}", "harness_option_refused",
            "The harness refused saved options: ${refused.joinToString()}")))
        if (acceptsMcp) connection.offer(input.mcp)
        val content = input.content(capabilities)
        val response = commands.withLock {
            val dispatch = reducer.submitted(input.runId)
            dispatched(input)
            val initial = firstPrompt
            val instructions = input.instructions?.takeIf { initial && it.isNotBlank() }
            firstPrompt = false
            val prompt = if (instructions == null) content else
                listOf(ContentBlock.Text("<kinuvo_context>\n$instructions\n</kinuvo_context>")) + content
            async(start = CoroutineStart.UNDISPATCHED) {
                try { connection.prompt(session, prompt) }
                catch (e: JsonRpcException) {
                    commands.withLock {
                        if (!reducer.rejected(dispatch)) throw e
                        firstPrompt = initial
                    }
                    throw ExecutionRejected(e.message, e)
                }
            }.also { if (!it.isCancelled) sent() }
        }.await()
        state.accepted()
        ExecutionAcceptance((response as? JsonObject)?.string("messageId"))
    }

    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
        val lane = reducer.lane ?: return dispatch(input)
        var sent = false
        try {
            return submits.withLock {
                try { dispatch(input) { sent = true }.also { lane.release() } }
                catch (e: Throwable) { withContext(NonCancellable) { lane.release() }; throw e }
            }
        } catch (e: CancellationException) {
            // A Stop before the prompt was written leaves the harness nothing to end, so nothing would ever report this turn's end.
            if (!sent) input.runId?.let { withContext(NonCancellable) { reducer.abandoned(it) } }
            throw e
        }
    }

    /** Under a binding, the lane hears of the turn once it can no longer be rejected, and of its end; without one this is [prompt]. */
    override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
        if (reducer.lane == null) return super.submit(input, steering)
        return prompt(input)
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
