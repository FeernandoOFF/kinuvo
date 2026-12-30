package kinuvo.harness.codex

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class CodexProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

val CodexJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
}

/** A JSON-RPC id: the wire allows integers and strings, and an integer never matches the string with the same digits. */
sealed interface RpcId {
    data class Num(val value: Long) : RpcId
    data class Str(val value: String) : RpcId

    fun toJson(): JsonPrimitive = when (this) {
        is Num -> JsonPrimitive(value)
        is Str -> JsonPrimitive(value)
    }

    companion object {
        fun from(element: JsonElement?): RpcId? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive is JsonNull) return null
            return if (primitive.isString) Str(primitive.content) else primitive.longOrNull?.let(::Num)
        }
    }
}

/** An error response; [code] is the JSON-RPC one. */
class CodexRpcError(val code: Long, message: String) : Exception(message)

internal const val METHOD_NOT_FOUND = -32601L
internal const val INTERNAL_ERROR = -32603L

internal sealed interface IncomingFrame {
    data class Response(val id: RpcId, val result: Result<JsonElement>) : IncomingFrame
    data class Request(val id: RpcId, val method: String, val params: JsonElement?) : IncomingFrame
    data class Notification(val method: String, val params: JsonElement?) : IncomingFrame
    data object Ignored : IncomingFrame
}

/** Codex omits `jsonrpc`; a frame is a request (method and id), notification (method), or response (id and result or error). */
internal fun decodeFrame(line: String): IncomingFrame {
    val frame = try {
        CodexJson.parseToJsonElement(line) as? JsonObject ?: throw CodexProtocolException("Frame is not an object")
    } catch (e: SerializationException) {
        throw CodexProtocolException("Malformed frame", e)
    }
    val method = (frame["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val rawId = frame["id"]
    val params = frame["params"]?.takeIf { it !is JsonNull }
    if (method != null) {
        if (rawId == null) return IncomingFrame.Notification(method, params)
        return IncomingFrame.Request(RpcId.from(rawId) ?: throw CodexProtocolException("Request with an invalid id"), method, params)
    }
    if (rawId is JsonNull) return IncomingFrame.Ignored
    val id = RpcId.from(rawId) ?: throw CodexProtocolException("Frame without a method or a valid id")
    (frame["error"] as? JsonObject)?.let { error ->
        val code = (error["code"] as? JsonPrimitive)?.longOrNull ?: INTERNAL_ERROR
        return IncomingFrame.Response(id, Result.failure(CodexRpcError(code, (error["message"] as? JsonPrimitive)?.contentOrNull ?: "Request failed")))
    }
    val result = frame["result"] ?: throw CodexProtocolException("Response without a result or an error")
    return IncomingFrame.Response(id, Result.success(result))
}

private fun frame(vararg parts: Pair<String, JsonElement?>) = buildJsonObject { parts.forEach { (key, value) -> if (value != null) put(key, value) } }.toString()

internal fun encodeRequest(id: Long, method: String, params: JsonElement?) =
    frame("id" to JsonPrimitive(id), "method" to JsonPrimitive(method), "params" to params)

internal fun encodeNotification(method: String, params: JsonElement? = null) =
    frame("method" to JsonPrimitive(method), "params" to params)

internal fun encodeResult(id: RpcId, result: JsonElement) = frame("id" to id.toJson(), "result" to result)

internal fun encodeError(id: RpcId, code: Long, message: String) =
    frame("id" to id.toJson(), "error" to buildJsonObject { put("code", code); put("message", message) })

/**
 * The numeric `codex --version` or `userAgent` version. Supported minors are the ones the live suite passed on: a newer one may add
 * tools Kinuvo's hook never sees.
 */
data class CodexVersion(val major: Int, val minor: Int, val patch: Int) {
    val supported get() = major == 0 && minor in SUPPORTED_MINORS

    override fun toString() = "$major.$minor.$patch"

    companion object {
        private val SUPPORTED_MINORS = 178..180
        val SupportedRange = "0.${SUPPORTED_MINORS.first} to 0.${SUPPORTED_MINORS.last}"
        private val Pattern = Regex("""(?<![\d.])(\d+)\.(\d+)\.(\d+)(?![\d.])""")

        fun parse(text: String): CodexVersion? = Pattern.find(text)?.let { match ->
            val (major, minor, patch) = match.destructured
            CodexVersion(major.toIntOrNull() ?: return null, minor.toIntOrNull() ?: return null, patch.toIntOrNull() ?: return null)
        }
    }
}

internal fun JsonElement.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
