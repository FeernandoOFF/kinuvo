package kinuvo.harness

import arrow.core.raise.Raise
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.flow.Flow

/**
 * A provider's models, provider-neutral: it lists them and streams one request as [ModelEvent]s. Every stream ends with
 * exactly one [ModelEvent.Finished] or [ModelEvent.Failed]; cancelling the collector cancels the provider's request.
 */
interface ModelClient {
    suspend fun models(): List<ModelInfo>
    fun stream(request: ModelRequest): Flow<ModelEvent>
}

/** One model request: [history] is the conversation in Session entries, sent as given after [instructions]; the caller picks it from the log. */
data class ModelRequest(
    val model: String,
    val instructions: String,
    val history: List<SessionEntry>,
    val tools: List<ToolSpec> = emptyList(),
    val parameters: ModelParameters = ModelParameters(),
)

/** Overrides of the provider's own parameters for the model; null keeps the provider's. */
data class ModelParameters(val temperature: Double? = null, val maxOutputTokens: Int? = null)

data class ModelUsage(val inputTokens: Int? = null, val outputTokens: Int? = null, val totalTokens: Int? = null)

enum class FinishReason { Stop, ToolCalls, Length, ContentFilter, Other }

sealed interface ModelEvent {
    data class TextDelta(val text: String) : ModelEvent
    data class ReasoningDelta(val text: String) : ModelEvent
    /** A whole reasoning item; [encrypted] is what providers need replayed. */
    data class Reasoning(val text: String, val id: String? = null, val encrypted: String? = null) : ModelEvent
    /** A complete tool call, its [arguments] a JSON object as text. */
    data class ToolCall(val id: String, val name: String, val arguments: String) : ModelEvent
    data class Finished(val reason: FinishReason, val usage: ModelUsage? = null) : ModelEvent
    data class Failed(val error: ModelError) : ModelEvent
}

/** Why a request failed. [retryable] is false for auth, quota and billing failures, which retrying never fixes. */
sealed interface ModelError {
    val message: String
    val retryable: Boolean get() = false

    data class Auth(override val message: String) : ModelError
    data class Quota(override val message: String) : ModelError
    data class RateLimited(override val message: String) : ModelError { override val retryable get() = true }
    data class Unavailable(override val message: String) : ModelError { override val retryable get() = true }
    /** The stream ended without a finish. */
    data class Incomplete(override val message: String) : ModelError
    data class Failed(override val message: String) : ModelError
}

/** What one request produced, as [ModelClient.complete] collects it. */
data class ModelResponse(
    val text: String,
    val reasoning: List<ModelEvent.Reasoning>,
    val toolCalls: List<ModelEvent.ToolCall>,
    val finish: FinishReason,
    val usage: ModelUsage?,
)

/** Streams [request] to its end, passing each event to [onEvent]; a failure is raised as its [ModelError]. */
context(raise: Raise<ModelError>)
suspend fun ModelClient.complete(request: ModelRequest, onEvent: suspend (ModelEvent) -> Unit = {}): ModelResponse {
    val text = StringBuilder()
    val reasoning = mutableListOf<ModelEvent.Reasoning>()
    val calls = mutableListOf<ModelEvent.ToolCall>()
    var finished: ModelEvent.Finished? = null
    var failed: ModelError? = null
    stream(request).collect { event ->
        if (finished != null || failed != null) return@collect
        onEvent(event)
        when (event) {
            is ModelEvent.TextDelta -> text.append(event.text)
            is ModelEvent.Reasoning -> reasoning += event
            is ModelEvent.ToolCall -> calls += event
            is ModelEvent.Finished -> finished = event
            is ModelEvent.Failed -> failed = event.error
            is ModelEvent.ReasoningDelta -> Unit
        }
    }
    failed?.let { raise.raise(it) }
    val end = finished ?: raise.raise(ModelError.Incomplete("The model's stream ended without a finish"))
    return ModelResponse(text.toString(), reasoning, calls, end.reason, end.usage)
}
