package kinuvo.harness.builtin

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
import kotlinx.coroutines.CancellationException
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
        val frames = flow { emitAll(model.executor.executeStreaming(prompt(request), llModel(request.model), request.tools.map { it.toDescriptor() })) }
        emitAll(frames.transformWhile { frame ->
            when (frame) {
                is StreamFrame.TextDelta -> if (frame.text.isNotEmpty()) emit(ModelEvent.TextDelta(frame.text))
                is StreamFrame.ReasoningDelta -> (frame.summary ?: frame.text)?.let { emit(ModelEvent.ReasoningDelta(it)) }
                is StreamFrame.ReasoningComplete -> emit(ModelEvent.Reasoning(
                    (frame.summary?.takeIf { it.isNotEmpty() } ?: frame.content).joinToString("\n\n"), frame.id, frame.encrypted))
                is StreamFrame.ToolCallDelta -> calls.delta(frame)
                is StreamFrame.ToolCallComplete -> calls.complete(frame)?.let { emit(it) }
                is StreamFrame.End -> {
                    calls.rest().forEach { emit(it) }
                    ended = true
                    emit(ModelEvent.Finished(finishReason(frame.finishReason, calls.any), frame.metaInfo.let {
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
        val prompt = SessionMessages(model).prompt(request.instructions, request.history)
        val overrides = request.parameters
        if (overrides.temperature == null && overrides.maxOutputTokens == null) return prompt
        val params = prompt.params
        return prompt.withParams(params.copy(overrides.temperature ?: params.temperature, overrides.maxOutputTokens ?: params.maxTokens,
            params.numberOfChoices, params.speculation, params.schema, params.toolChoice, params.user, params.additionalProperties))
    }

    private fun llModel(id: String): LLModel = if (id == model.model.id) model.model else model.model.copy(id = id)
}

/** [list] is the provider's own model list; Koog's discovery isn't implemented by every client. */
fun AgentModel.modelClient(list: suspend () -> List<ModelInfo> = { listOf(model.info()) }): ModelClient = KoogModelClient(this, list)

/** Tool calls some providers stream only in parts. A call is known by its index and its ID alike, whichever a frame carries. */
private class ToolCallAssembly {
    private class Pending(var id: String? = null, var name: String? = null, val arguments: StringBuilder = StringBuilder())

    private val pending = mutableListOf<Pending>()
    private val keys = mutableMapOf<String, Pending>()
    private var last: Pending? = null
    var any = false
        private set

    private fun find(index: Int?, id: String?) = index?.let { keys["#$it"] } ?: id?.let { keys["@$it"] }
        ?: last?.takeIf { index == null && id == null }

    fun delta(frame: StreamFrame.ToolCallDelta) {
        val call = find(frame.index, frame.id) ?: Pending().also { pending += it }
        frame.index?.let { keys["#$it"] = call }
        frame.id?.let { keys["@$it"] = call; if (call.id == null) call.id = it }
        if (call.name == null) call.name = frame.name
        frame.content?.let { call.arguments.append(it) }
        last = call
    }

    fun complete(frame: StreamFrame.ToolCallComplete): ModelEvent.ToolCall? {
        if (!complete(frame.content)) return null
        val assembled = find(frame.index, frame.id)
        // Koog closes header-only calls on index switches, before their argument deltas arrive.
        if (assembled?.arguments?.isEmpty() == true && frame.content.trim() == "{}") return null
        assembled?.also { call ->
            pending -= call
            keys.values.removeAll { it === call }
            if (last === call) last = null
        }
        any = true
        return ModelEvent.ToolCall(frame.id?.takeIf { it.isNotEmpty() } ?: assembled?.id ?: Uuid.random().toString(),
            frame.name.ifEmpty { assembled?.name.orEmpty() }, frame.content)
    }

    fun rest(): List<ModelEvent.ToolCall> = pending.mapNotNull { call ->
        val name = call.name ?: return@mapNotNull null
        val arguments = call.arguments.toString().ifEmpty { "{}" }
        if (!complete(arguments)) return@mapNotNull null
        ModelEvent.ToolCall(call.id ?: Uuid.random().toString(), name, arguments)
    }.also { if (it.isNotEmpty()) any = true; pending.clear(); keys.clear(); last = null }
}

private fun complete(arguments: String) = runCatching { Json.parseToJsonElement(arguments) }.getOrNull() is JsonObject

private fun finishReason(reason: String?, calls: Boolean): FinishReason = when (reason?.lowercase()) {
    null, "stop", "end_turn", "completed", "stop_sequence" -> if (calls) FinishReason.ToolCalls else FinishReason.Stop
    "tool_calls", "tool_use", "function_call" -> FinishReason.ToolCalls
    "length", "max_tokens", "max_output_tokens", "incomplete" -> FinishReason.Length
    "content_filter", "safety", "refusal" -> FinishReason.ContentFilter
    else -> if (calls) FinishReason.ToolCalls else FinishReason.Other
}

/** [original] is classified as the executor's retries see it; [reported]'s message, the provider's friendlier one, is what callers get. */
internal fun modelError(original: Throwable, reported: Throwable = original): ModelError {
    val raw = original.message.orEmpty()
    val message = reported.message ?: original.message ?: original::class.simpleName ?: "Model request failed"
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
