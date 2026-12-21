package kinuvo.harness.claudecode

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal enum class DeltaKind { Text, Thinking, Json }

/** One partial-message `stream_event`, reduced to what the reducer acts on. */
internal sealed interface StreamInput {
    data class MessageStart(val messageId: String?) : StreamInput
    data class BlockStart(val index: Int, val type: String?, val text: String, val toolId: String?, val toolName: String?) : StreamInput
    data class Delta(val index: Int, val kind: DeltaKind, val value: String) : StreamInput
    data class BlockStop(val index: Int) : StreamInput
    data object Ignored : StreamInput
}

internal fun decodeStreamEvent(event: JsonObject): StreamInput {
    fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    fun index() = (event["index"] as? JsonPrimitive)?.intOrNull ?: throw ClaudeCodeProtocolException("Stream event without an index")
    return when (event.string("type")) {
        "message_start" -> StreamInput.MessageStart((event["message"] as? JsonObject)?.string("id"))
        "content_block_start" -> {
            val block = event["content_block"] as? JsonObject ?: throw ClaudeCodeProtocolException("Block start without a block")
            StreamInput.BlockStart(index(), block.string("type"), block.string("text") ?: block.string("thinking").orEmpty(), block.string("id"), block.string("name"))
        }
        "content_block_delta" -> {
            val delta = event["delta"] as? JsonObject ?: throw ClaudeCodeProtocolException("Block delta without a delta")
            when (delta.string("type")) {
                "text_delta" -> StreamInput.Delta(index(), DeltaKind.Text, delta.string("text").orEmpty())
                "thinking_delta" -> StreamInput.Delta(index(), DeltaKind.Thinking, delta.string("thinking").orEmpty())
                "input_json_delta" -> StreamInput.Delta(index(), DeltaKind.Json, delta.string("partial_json").orEmpty())
                else -> StreamInput.Ignored
            }
        }
        "content_block_stop" -> StreamInput.BlockStop(index())
        else -> StreamInput.Ignored
    }
}
