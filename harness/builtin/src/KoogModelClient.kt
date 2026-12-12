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
import kotlinx.coroutines.flow.transform
import kotlin.uuid.Uuid

/** [ModelClient] over a provider's Koog executor, the one place Koog meets the port. Retries are the executor's: only before output. */
class KoogModelClient(
    private val model: AgentModel,
    private val list: suspend () -> List<ModelInfo> = { model.executor.models().map { it.info() } },
) : ModelClient {
    override suspend fun models() = list()

    override fun stream(request: ModelRequest): Flow<ModelEvent> = flow {
        val calls = ToolCallAssembly()
        var ended = false
        val frames = flow { emitAll(model.executor.executeStreaming(prompt(request), llModel(request.model), request.tools.map { it.toDescriptor() })) }
        emitAll(frames.transform { frame ->
            if (ended) return@transform
            when (frame) {
                is StreamFrame.TextDelta -> if (frame.text.isNotEmpty()) emit(ModelEvent.TextDelta(frame.text))
                is StreamFrame.ReasoningDelta -> (frame.summary ?: frame.text)?.let { emit(ModelEvent.ReasoningDelta(it)) }
                is StreamFrame.ReasoningComplete -> emit(ModelEvent.Reasoning(
                    (frame.summary?.takeIf { it.isNotEmpty() } ?: frame.content).joinToString("\n\n"), frame.id, frame.encrypted))
                is StreamFrame.ToolCallDelta -> calls.delta(frame)
                is StreamFrame.ToolCallComplete -> emit(calls.complete(frame))
                is StreamFrame.End -> {
                    calls.rest().forEach { emit(it) }
                    ended = true
                    emit(ModelEvent.Finished(finishReason(frame.finishReason, calls.any), frame.metaInfo.let {
                        ModelUsage(it.inputTokensCount, it.outputTokensCount, it.totalTokensCount)
                    }.takeIf { it != ModelUsage() }))
                }
                is StreamFrame.TextComplete -> Unit
            }
        }.onCompletion { cause ->
            if (cause == null && !ended) emit(ModelEvent.Failed(ModelError.Incomplete("The model's stream ended without a finish")))
        }.catch { e ->
            if (e is CancellationException) throw e
            emit(ModelEvent.Failed(modelError(model.failure(e))))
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

fun AgentModel.modelClient(): ModelClient = KoogModelClient(this)

/** Tool calls some providers stream only in parts, keyed by index, else by ID. */
private class ToolCallAssembly {
    private class Pending(var id: String?, var name: String?, val arguments: StringBuilder = StringBuilder())

    private val pending = linkedMapOf<String, Pending>()
    private var last: String? = null
    var any = false
        private set

    fun delta(frame: StreamFrame.ToolCallDelta) {
        val key = frame.index?.let { "#$it" } ?: frame.id ?: last ?: "#0"
        last = key
        val call = pending.getOrPut(key) { Pending(frame.id, frame.name) }
        if (call.id == null) call.id = frame.id
        if (call.name == null) call.name = frame.name
        frame.content?.let { call.arguments.append(it) }
    }

    fun complete(frame: StreamFrame.ToolCallComplete): ModelEvent.ToolCall {
        val key = frame.index?.let { "#$it" }?.takeIf { it in pending } ?: pending.entries.firstOrNull { it.value.id == frame.id }?.key
        val assembled = key?.let { pending.remove(it) }
        any = true
        return ModelEvent.ToolCall(frame.id ?: assembled?.id ?: Uuid.random().toString(), frame.name, frame.content)
    }

    fun rest(): List<ModelEvent.ToolCall> = pending.values.mapNotNull { call ->
        call.name?.let { ModelEvent.ToolCall(call.id ?: Uuid.random().toString(), it, call.arguments.toString().ifEmpty { "{}" }) }
    }.also { if (it.isNotEmpty()) any = true; pending.clear() }
}

private fun finishReason(reason: String?, calls: Boolean): FinishReason = when (reason?.lowercase()) {
    null, "stop", "end_turn", "completed", "stop_sequence" -> if (calls) FinishReason.ToolCalls else FinishReason.Stop
    "tool_calls", "tool_use", "function_call" -> FinishReason.ToolCalls
    "length", "max_tokens", "max_output_tokens", "incomplete" -> FinishReason.Length
    "content_filter", "safety", "refusal" -> FinishReason.ContentFilter
    else -> if (calls) FinishReason.ToolCalls else FinishReason.Other
}

internal fun modelError(e: Throwable): ModelError {
    val message = e.message ?: e::class.simpleName ?: "Model request failed"
    return when {
        AUTH.containsMatchIn(message) -> ModelError.Auth(message)
        QUOTA.containsMatchIn(message) -> ModelError.Quota(message)
        RATE_LIMIT.containsMatchIn(message) -> ModelError.RateLimited(message)
        UNAVAILABLE.containsMatchIn(message) -> ModelError.Unavailable(message)
        else -> ModelError.Failed(message)
    }
}

private val AUTH = Regex("\\b(401|403)\\b|invalid.{0,10}api.{0,5}key|unauthori[sz]ed", RegexOption.IGNORE_CASE)
private val QUOTA = Regex("insufficient_quota|quota.{0,30}(exceeded|exhausted)|usage[_ -]limit|billing", RegexOption.IGNORE_CASE)
private val RATE_LIMIT = Regex("\\b429\\b|rate.?limit", RegexOption.IGNORE_CASE)
private val UNAVAILABLE = Regex("\\b(500|502|503|504|529)\\b|unavailable|overloaded|\\btimed? ?out\\b", RegexOption.IGNORE_CASE)

private fun LLModel.info() = ModelInfo(id, tools = supports(LLMCapability.Tools), context = contextLength?.toInt())
