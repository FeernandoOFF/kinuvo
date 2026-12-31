package kinuvo.harness.builtin

import ai.koog.agents.core.agent.config.MissingToolsConversionStrategy
import ai.koog.agents.core.agent.config.ToolCallDescriber
import ai.koog.prompt.Prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelClient
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelRequest
import kinuvo.harness.ModelUsage
import kinuvo.harness.builtin.tools.toDescriptor
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.tool.ToolNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.uuid.Uuid

/** [ModelClient] over a provider's Koog executor, the one place Koog meets the port. Retries are the executor's: only before output. */
class KoogModelClient(private val model: AgentModel, private val list: suspend () -> List<ModelInfo>) : ModelClient {
    override suspend fun models() = list()

    override fun stream(request: ModelRequest): Flow<ModelEvent> = flow {
        val calls = ToolCallAssembly()
        var ended = false
        val tools = request.tools.map { it.toDescriptor() }
        // As Koog's agents do by default: calls and results of tools this request doesn't offer are sent as text, which every provider accepts.
        val frames = flow { emitAll(model.executor.executeStreaming(missingTools.convertPrompt(prompt(request), tools), llModel(request.model), tools)) }
        val capture = currentCoroutineContext()[TokenUsageCapture]
        emitAll(frames.transformWhile { frame ->
            // Raw frames time the first token, e.g. a tool call's first delta, before a complete call is assembled.
            capture?.recordFrame?.invoke(frame)
            when (frame) {
                is StreamFrame.TextDelta -> if (frame.text.isNotEmpty()) emit(ModelEvent.TextDelta(frame.text))
                is StreamFrame.ReasoningDelta -> (frame.summary ?: frame.text)?.let { emit(ModelEvent.ReasoningDelta(it)) }
                is StreamFrame.ReasoningComplete -> emit(ModelEvent.Reasoning(
                    (frame.summary?.takeIf { it.isNotEmpty() } ?: frame.content).joinToString("\n\n"), frame.id, frame.encrypted))
                is StreamFrame.ToolCallDelta -> calls.delta(frame)
                is StreamFrame.ToolCallComplete -> calls.complete(frame)
                is StreamFrame.End -> {
                    val reason = finishReason(frame.finishReason, false)
                    val completed = calls.finish(reason)
                    completed.forEach { emit(it) }
                    ended = true
                    emit(ModelEvent.Finished(finishReason(frame.finishReason, completed.isNotEmpty()), frame.metaInfo.let {
                        ModelUsage(it.inputTokensCount, it.outputTokensCount, it.totalTokensCount)
                    }.takeIf { it != ModelUsage() }))
                }
                is StreamFrame.TextComplete -> Unit
            }
            !ended
        }.onCompletion { cause ->
            if (cause == null && !ended) emit(ModelEvent.Failed(ModelError.Incomplete("The model's stream ended without a finish")))
        }.catch { e ->
            if (e is CancellationException) throw e
            if (!ended) emit(ModelEvent.Failed(modelError(e, model.failure(e))))
        })
    }

    private fun prompt(request: ModelRequest): Prompt {
        val prompt = SessionMessages(model, request.tools.any { it.name == ToolNames.GENERATE_IMAGE }).request(request.instructions, request.history)
        val overrides = request.parameters
        if (overrides.temperature == null && overrides.maxOutputTokens == null) return prompt
        val params = prompt.params
        return prompt.withParams(params.copy(overrides.temperature ?: params.temperature, overrides.maxOutputTokens ?: params.maxTokens,
            params.numberOfChoices, params.speculation, params.schema, params.toolChoice, params.user, params.additionalProperties))
    }

    private fun llModel(id: String): LLModel = if (id == model.model.id) model.model else model.model.copy(id = id)
}

private val missingTools = MissingToolsConversionStrategy.Missing(ToolCallDescriber.JSON)

/** [list] is the provider's own model list; Koog's discovery isn't implemented by every client. */
fun AgentModel.modelClient(list: suspend () -> List<ModelInfo> = { listOf(model.info()) }): ModelClient = KoogModelClient(this, list)

private class ToolCallAssembly {
    private class Pending(var id: String? = null, var name: String? = null) {
        val arguments = StringBuilder()
        var completionName: String? = null
        var sawDelta = false
        var completion: String? = null
    }

    private val pending = mutableListOf<Pending>()
    private val ids = mutableMapOf<String, Pending>()
    private val indices = mutableMapOf<Int, Pending>()
    private var last: Pending? = null

    private fun call(index: Int?, rawId: String?): Pending {
        val id = rawId?.takeIf { it.isNotEmpty() }
        val call = id?.let { ids[it] }
            ?: index?.let { indices[it] }?.takeIf { id == null || it.id == null || it.id == id }
            ?: last?.takeIf { index == null && id == null }
            ?: Pending().also { pending += it }
        if (call.id == null) call.id = id
        call.id?.let { ids[it] = call }
        index?.let { indices[it] = call }
        last = call
        return call
    }

    fun delta(frame: StreamFrame.ToolCallDelta) {
        val call = call(frame.index, frame.id)
        frame.name?.takeIf { it.isNotEmpty() }?.let { call.name = call.name.orEmpty() + it }
        call.sawDelta = true
        frame.content?.let { call.arguments.append(it) }
    }

    fun complete(frame: StreamFrame.ToolCallComplete) {
        val call = call(frame.index, frame.id)
        if (call.completionName == null) call.completionName = frame.name.takeIf { it.isNotEmpty() }
        if (complete(frame.content)) call.completion = frame.content
    }

    fun finish(reason: FinishReason): List<ModelEvent.ToolCall> = pending.mapNotNull { call ->
        val name = call.name ?: call.completionName ?: return@mapNotNull null
        // Deltas span Koog's segment snapshots; {} in a header's snapshot may be synthetic.
        val arguments = if (call.sawDelta) call.arguments.toString().ifEmpty {
            call.completion?.takeUnless { it.trim() == "{}" }
                ?: if (reason == FinishReason.Stop || reason == FinishReason.ToolCalls) "{}" else return@mapNotNull null
        } else call.completion ?: return@mapNotNull null
        if (!complete(arguments)) return@mapNotNull null
        ModelEvent.ToolCall(call.id ?: Uuid.random().toString(), name, arguments)
    }
}

private fun complete(arguments: String) = runCatching { Json.parseToJsonElement(arguments) }.getOrNull() is JsonObject

private fun finishReason(reason: String?, calls: Boolean): FinishReason = when (reason?.lowercase()) {
    null, "stop", "end_turn", "completed", "stop_sequence" -> if (calls) FinishReason.ToolCalls else FinishReason.Stop
    "tool_calls", "tool_use", "function_call" -> FinishReason.ToolCalls
    "length", "max_tokens", "max_output_tokens", "incomplete" -> FinishReason.Length
    "content_filter", "safety", "refusal" -> FinishReason.ContentFilter
    else -> if (calls) FinishReason.ToolCalls else FinishReason.Other
}

/** [message] with what [error] was caused by when it doesn't say, e.g. Koog's bare "Error from client: codex". */
private fun withCause(message: String, error: Throwable): String {
    val root = generateSequence(error.cause) { it.cause }.lastOrNull() ?: return message
    val cause = listOfNotNull(root::class.simpleName, root.message).joinToString(": ")
    return if (root.message?.let { it in message } == true) message else "$message\n$cause"
}

/** [original] is classified as the executor's retries see it; [reported]'s message, the provider's friendlier one, is what callers get. */
internal fun modelError(original: Throwable, reported: Throwable = original): ModelError {
    val raw = original.message.orEmpty()
    val message = (reported.message ?: original::class.simpleName ?: "Model request failed").let { if (reported === original) withCause(it, original) else it }
    return when {
        AUTH_FAILURE.containsMatchIn(raw) -> ModelError.Auth(message)
        QUOTA_FAILURE.containsMatchIn(raw) -> ModelError.Quota(message)
        !retryable(raw) -> ModelError.Failed(message)
        RATE_LIMIT.containsMatchIn(raw) -> ModelError.RateLimited(message)
        else -> ModelError.Unavailable(message)
    }
}

private val RATE_LIMIT = Regex("\\b429\\b|rate.?limit|too many requests", RegexOption.IGNORE_CASE)

private fun LLModel.info() = ModelInfo(id, tools = supports(LLMCapability.Tools), context = contextLength?.toInt())
