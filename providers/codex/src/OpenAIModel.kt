package kinuvo.providers.codex

import kinuvo.harness.AgentConfig
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIResponsesParams
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.clients.openai.models.OpenAIInclude
import ai.koog.prompt.executor.clients.openai.models.ReasoningConfig
import ai.koog.prompt.executor.clients.openai.models.ReasoningSummary
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import kinuvo.harness.builtin.*
import kinuvo.server.*
import kinuvo.protocol.session.Attachment
import kinuvo.protocol.model.ModelInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

fun openAIModel(config: AgentConfig, client: LLMClient, info: ModelInfo? = null,
    attachments: ((Attachment) -> ByteArray)? = null,
): AgentModel = openAIModel(config, koogExecutor(client), info, attachments)

fun openAIModel(config: AgentConfig, executor: PromptExecutor, info: ModelInfo? = null,
    attachments: ((Attachment) -> ByteArray)? = null,
): AgentModel {
    val model = (info ?: ModelInfo(config.model)).llModel(LLMProvider.OpenAI, buildList {
        add(LLMCapability.OpenAIEndpoint.Responses)
        if (responsesFileTypes(info).isNotEmpty()) add(LLMCapability.Document)
    })
    return AgentModel(executor, model, parameters = { instructions ->
        OpenAIResponsesParams(
            store = false,
            include = listOf(OpenAIInclude.REASONING_ENCRYPTED_CONTENT),
            parallelToolCalls = false,
            reasoning = if (config.reasoning == "none" || !model.supports(LLMCapability.Thinking)) null else ReasoningConfig(effort = effort(config.reasoning), summary = summary(config.reasoningSummary)),
            additionalProperties = if (instructions.isBlank()) emptyMap() else mapOf("instructions" to JsonPrimitive(instructions)),
        )
    }, attachments = attachments, instructionsInPrompt = false, failure = { friendly(config, it) })
}

internal fun responsesFileTypes(model: ModelInfo?): Set<String> = buildSet {
    if ("text" in model?.input.orEmpty()) {
        add("application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        add("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
        add("application/vnd.openxmlformats-officedocument.presentationml.presentation")
    }
    if ("image" in model?.input.orEmpty()) add("application/pdf")
}

internal fun friendly(config: AgentConfig, e: Throwable): Throwable {
    val http = generateSequence(e) { it.cause }.filterIsInstance<KoogHttpClientException>().firstOrNull()
    return when (val status = http?.statusCode) {
        401, 403 -> if (config.provider == "openai") IllegalStateException("OpenAI rejected the API key ($status). Check OPENAI_API_KEY on the Server.", e) else IllegalStateException("Codex rejected the login ($status). Run `kinuvo login` or `codex login` and try again.", e)
        429 -> if (config.provider == "openai") IllegalStateException("OpenAI rate or usage limit reached (429). Check your API account limits.", e) else IllegalStateException("Codex usage limit reached (429). Check the usage indicator for when it resets.", e)
        null -> e
        else -> IllegalStateException("${if (config.provider == "openai") "OpenAI" else "Codex"} request failed ($status): ${errorDetail(http?.errorBody) ?: e.message?.lineSequence()?.firstOrNull { it.startsWith("Message") }.orEmpty()}".trim(), e)
    }
}

/** The reason in an API error [body]: OpenAI sends `{"error":{"message"}}`, the ChatGPT backend `{"detail"}`. */
private fun errorDetail(body: String?): String? {
    val root = body?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
    val message = (root["error"] as? JsonObject)?.get("message") ?: root["detail"]
    return (message as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.take(300)
}

private fun summary(value: String) =
    if (value.equals("none", ignoreCase = true)) null
    else ReasoningSummary.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: ReasoningSummary.AUTO

private fun effort(value: String) = ReasoningEffort.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    ?: ReasoningEffort.MEDIUM
