package kinuvo.harness.claudecode

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

sealed interface ContentBlock {
    data class Text(val text: String) : ContentBlock
    data class Thinking(val thinking: String) : ContentBlock
    data class ToolUse(val id: String, val name: String, val input: JsonObject) : ContentBlock
    data class ToolResult(val toolUseId: String, val content: JsonElement?, val isError: Boolean) : ContentBlock
    data class Unknown(val raw: JsonObject) : ContentBlock
}

@Serializable
data class McpServerStatus(val name: String, val status: String? = null)

@Serializable
data class Usage(
    @SerialName("input_tokens") val inputTokens: Long = 0,
    @SerialName("output_tokens") val outputTokens: Long = 0,
    @SerialName("cache_creation_input_tokens") val cacheCreationInputTokens: Long = 0,
    @SerialName("cache_read_input_tokens") val cacheReadInputTokens: Long = 0,
)

@Serializable
data class ApiMessage(
    val id: String? = null,
    val role: String? = null,
    val model: String? = null,
    val content: JsonElement? = null,
    @SerialName("stop_reason") val stopReason: String? = null,
) {
    val blocks: List<ContentBlock>
        get() = when (content) {
            is JsonPrimitive -> if (content.isString) listOf(ContentBlock.Text(content.content)) else emptyList()
            is JsonArray -> content.map(::decodeBlock)
            else -> emptyList()
        }
}

sealed interface OutputMessage {
    val sessionId: String?

    @Serializable
    data class SystemInit(
        @SerialName("session_id") override val sessionId: String? = null,
        val uuid: String? = null,
        val cwd: String? = null,
        val tools: List<String> = emptyList(),
        @SerialName("mcp_servers") val mcpServers: List<McpServerStatus> = emptyList(),
        val model: String? = null,
        val permissionMode: String? = null,
        @SerialName("claude_code_version") val claudeCodeVersion: String? = null,
    ) : OutputMessage

    @Serializable
    data class Assistant(
        val message: ApiMessage,
        @SerialName("parent_tool_use_id") val parentToolUseId: String? = null,
        val uuid: String? = null,
        @SerialName("session_id") override val sessionId: String? = null,
    ) : OutputMessage

    @Serializable
    data class User(
        val message: ApiMessage,
        @SerialName("parent_tool_use_id") val parentToolUseId: String? = null,
        val uuid: String? = null,
        @SerialName("session_id") override val sessionId: String? = null,
        val isSynthetic: Boolean? = null,
    ) : OutputMessage

    @Serializable
    data class StreamEvent(
        val event: JsonObject,
        @SerialName("parent_tool_use_id") val parentToolUseId: String? = null,
        val uuid: String? = null,
        @SerialName("session_id") override val sessionId: String? = null,
    ) : OutputMessage

    @Serializable
    data class Result(
        val subtype: String,
        @SerialName("is_error") val isError: Boolean = false,
        val result: String? = null,
        val errors: List<String> = emptyList(),
        @SerialName("stop_reason") val stopReason: String? = null,
        @SerialName("num_turns") val numTurns: Int? = null,
        @SerialName("duration_ms") val durationMs: Long? = null,
        @SerialName("total_cost_usd") val totalCostUsd: Double? = null,
        val usage: Usage? = null,
        val uuid: String? = null,
        @SerialName("session_id") override val sessionId: String? = null,
    ) : OutputMessage

    /** A known envelope type with a subtype Kinuvo does not interpret: status, hooks, tasks, rate limits. */
    data class Other(val type: String, val subtype: String?, val raw: JsonObject) : OutputMessage {
        override val sessionId: String? get() = (raw["session_id"] as? JsonPrimitive)?.contentOrNull
    }
}

internal fun decodeBlock(element: JsonElement): ContentBlock {
    val obj = element as? JsonObject ?: return ContentBlock.Unknown(JsonObject(emptyMap()))
    fun string(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    return when (string("type")) {
        "text" -> string("text")?.let(ContentBlock::Text)
        "thinking" -> string("thinking")?.let(ContentBlock::Thinking)
        "tool_use" -> {
            val id = string("id")
            val name = string("name")
            if (id != null && name != null) ContentBlock.ToolUse(id, name, obj["input"] as? JsonObject ?: JsonObject(emptyMap())) else null
        }
        "tool_result" -> string("tool_use_id")?.let {
            ContentBlock.ToolResult(it, obj["content"], (obj["is_error"] as? JsonPrimitive)?.booleanOrNull ?: false)
        }
        else -> null
    } ?: ContentBlock.Unknown(obj)
}

internal fun decodeOutput(type: String, raw: JsonObject): OutputMessage? {
    val subtype = (raw["subtype"] as? JsonPrimitive)?.contentOrNull
    return when (type) {
        "system" -> if (subtype == "init") ClaudeCodeJson.decodeFromJsonElement(OutputMessage.SystemInit.serializer(), raw) else OutputMessage.Other(type, subtype, raw)
        "assistant" -> ClaudeCodeJson.decodeFromJsonElement(OutputMessage.Assistant.serializer(), raw)
        "user" -> ClaudeCodeJson.decodeFromJsonElement(OutputMessage.User.serializer(), raw)
        "stream_event" -> ClaudeCodeJson.decodeFromJsonElement(OutputMessage.StreamEvent.serializer(), raw)
        "result" -> ClaudeCodeJson.decodeFromJsonElement(OutputMessage.Result.serializer(), raw)
        else -> null
    }
}
