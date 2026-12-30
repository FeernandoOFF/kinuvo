package kinuvo.harness.claudecode

import kinuvo.protocol.execution.HarnessModel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

class ClaudeCodeProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

val ClaudeCodeJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
    classDiscriminator = "subtype"
}

@Serializable
enum class ClaudeCodePermissionMode(val wire: String) {
    @SerialName("default") Default("default"),
    @SerialName("acceptEdits") AcceptEdits("acceptEdits"),
    @SerialName("plan") Plan("plan"),
    @SerialName("dontAsk") DontAsk("dontAsk");

    companion object {
        /** Bypass modes and the classifier-driven `auto` are deliberately not representable. */
        fun fromWire(value: String): ClaudeCodePermissionMode =
            entries.firstOrNull { it.wire == value } ?: throw IllegalArgumentException("Permission mode '$value' is not allowed")
    }
}

@Serializable
enum class HookFailure {
    @SerialName("continue") Continue,
    @SerialName("block") Block,
}

@Serializable
data class HookMatcher(
    val matcher: String? = null,
    val hookCallbackIds: List<String>,
    val timeout: Int? = null,
    val onFailure: HookFailure? = null,
)

/** Outgoing `control_request` payloads; `subtype` is the serial name. */
@Serializable
sealed interface ClaudeCodeRequest {
    @Serializable @SerialName("initialize")
    data class Initialize(val hooks: Map<String, List<HookMatcher>>? = null, val sdkMcpServers: List<String>? = null) : ClaudeCodeRequest

    @Serializable @SerialName("interrupt")
    data object Interrupt : ClaudeCodeRequest

    @Serializable @SerialName("set_permission_mode")
    data class SetPermissionMode(val mode: ClaudeCodePermissionMode) : ClaudeCodeRequest

    @Serializable @SerialName("set_model")
    data class SetModel(val model: String? = null) : ClaudeCodeRequest

    @Serializable @SerialName("get_hooks_listing")
    data object GetHooksListing : ClaudeCodeRequest

    @Serializable @SerialName("get_settings")
    data object GetSettings : ClaudeCodeRequest

    @Serializable @SerialName("mcp_set_servers")
    data class McpSetServers(val servers: Map<String, ClaudeCodeHttpMcp>) : ClaudeCodeRequest

    @Serializable @SerialName("mcp_status")
    data object McpStatus : ClaudeCodeRequest
}

@Serializable
data class ClaudeCodeHttpMcp(val type: String, val url: String, val headers: Map<String, String>) {
    override fun toString() = "ClaudeCodeHttpMcp($type, $url)"
}

@Serializable
internal data class McpSetServersResult(val added: List<String> = emptyList(), val removed: List<String> = emptyList(), val errors: Map<String, String> = emptyMap())

@Serializable
internal data class McpStatusResponse(val mcpServers: List<ClaudeCodeMcpStatus>)

@Serializable
internal data class ClaudeCodeMcpStatus(val name: String, val status: String, val source: String? = null, val config: JsonObject? = null)

/** The server a `mcp__*` call is for, as the CLI reports it; the name and tool prefix alone are never trusted. */
data class ClaudeCodeMcpProvenance(val name: String, val source: String)

internal fun JsonObject.mcpProvenance(): ClaudeCodeMcpProvenance? {
    val server = this["mcp_server"] as? JsonObject ?: return null
    return ClaudeCodeMcpProvenance(server.string("name") ?: return null, server.string("source") ?: return null)
}

/** The success body of `initialize`; unknown capabilities and fields are ignored. */
@Serializable
data class InitializeResponse(
    @SerialName("claude_code_version") val claudeCodeVersion: String? = null,
    @SerialName("current_permission_mode") val currentPermissionMode: String? = null,
    @SerialName("hooks_applied") val hooksApplied: Boolean? = null,
    @SerialName("hook_on_failure_supported") val hookOnFailureSupported: Boolean? = null,
    @SerialName("session_state") val sessionState: String? = null,
    @SerialName("work_in_flight") val workInFlight: WorkInFlight? = null,
    val capabilities: List<String> = emptyList(),
    val models: List<JsonElement> = emptyList(),
)

/** A model the CLI offers. The entry whose [value] is [DEFAULT] stands for the CLI's own choice, named by its [resolvedModel]. */
@Serializable
data class ClaudeCodeModel(val value: String, val displayName: String? = null, val description: String? = null, val resolvedModel: String? = null, val overflow: Boolean = false) {
    companion object { const val DEFAULT = "default" }
}

/** The models to choose from; an entry of another shape is left out rather than failing the handshake. */
internal fun InitializeResponse.offeredModels(): List<HarnessModel> {
    val listed = models.mapNotNull {
        try { ClaudeCodeJson.decodeFromJsonElement(ClaudeCodeModel.serializer(), it) } catch (e: SerializationException) { null }
    }
    val default = listed.firstOrNull { it.value == ClaudeCodeModel.DEFAULT }?.resolvedModel
    val named = listed.filter { it.value != ClaudeCodeModel.DEFAULT }
    val chosen = named.firstOrNull { default != null && it.resolvedModel == default }
    return named.map { HarnessModel(it.value, it.displayName ?: it.value, it.description, it === chosen, it.overflow) }
}

@Serializable
data class WorkInFlight(
    @SerialName("background_tasks") val backgroundTasks: Int,
    @SerialName("session_crons") val sessionCrons: Int,
    val busy: Boolean,
)

/** The hooks the CLI lists, with the policy that can disable or add some; unknown fields are ignored. Callback-only SDK hooks are never listed. */
@Serializable
internal data class HooksListing(
    val hooks: List<JsonElement>,
    val events: List<JsonElement> = emptyList(),
    val policy: HooksPolicy,
    val safeMode: JsonElement? = null,
    val bareMode: JsonElement? = null,
    val errors: List<JsonElement> = emptyList(),
)

@Serializable
internal data class HooksPolicy(
    val disabledByPolicy: Boolean,
    val managedOnly: Boolean,
    val pluginOnly: Boolean,
    val allDisabled: Boolean,
    val policyHookCount: Int,
    val policyUnreadable: Boolean? = null,
)

/** The success body of `get_settings`; unknown fields are ignored. */
@Serializable
internal data class SettingsResponse(
    val effective: JsonObject,
    val sources: List<SettingsSource>,
    @SerialName("served_settings_state") val servedSettingsState: String,
)

@Serializable
internal data class SettingsSource(val source: String, val settings: JsonObject)

/** Incoming `control_request` payloads. */
sealed interface IncomingRequest {
    data class HookCallback(val callbackId: String, val input: JsonObject, val toolUseId: String?) : IncomingRequest
    data class CanUseTool(
        val toolName: String,
        val input: JsonObject,
        val toolUseId: String?,
        val blockedPath: String?,
        val decisionReason: String?,
        val mcpServer: ClaudeCodeMcpProvenance? = null,
    ) : IncomingRequest
    data class McpMessage(val serverName: String, val message: JsonObject) : IncomingRequest
    data class Unsupported(val subtype: String?, val raw: JsonObject, val reason: String) : IncomingRequest
}

sealed interface IncomingFrame {
    data class ControlRequest(val requestId: String, val request: IncomingRequest) : IncomingFrame
    data class ControlResponse(val requestId: String, val result: Result<JsonObject>) : IncomingFrame
    data class ControlCancel(val requestId: String) : IncomingFrame
    data class Output(val message: OutputMessage) : IncomingFrame
    data class Unknown(val type: String?, val raw: JsonObject) : IncomingFrame
}

class ClaudeCodeRequestFailed(message: String) : Exception(message)

fun decodeFrame(line: String): IncomingFrame {
    val raw = try {
        ClaudeCodeJson.parseToJsonElement(line) as? JsonObject ?: throw ClaudeCodeProtocolException("Frame is not a JSON object")
    } catch (e: SerializationException) {
        throw ClaudeCodeProtocolException("Frame is not valid JSON", e)
    }
    val type = raw.string("type")
    try {
        return when (type) {
            "control_request" -> IncomingFrame.ControlRequest(raw.required("request_id"), decodeRequest(raw["request"] as? JsonObject ?: throw ClaudeCodeProtocolException("control_request without request")))
            "control_response" -> decodeResponse(raw["response"] as? JsonObject ?: throw ClaudeCodeProtocolException("control_response without response"))
            "control_cancel_request" -> IncomingFrame.ControlCancel(raw.required("request_id"))
            "system", "assistant", "user", "stream_event", "result" ->
                decodeOutput(type, raw)?.let(IncomingFrame::Output) ?: IncomingFrame.Unknown(type, raw)
            else -> IncomingFrame.Unknown(type, raw)
        }
    } catch (e: SerializationException) {
        throw ClaudeCodeProtocolException("Malformed $type frame", e)
    } catch (e: IllegalArgumentException) {
        throw ClaudeCodeProtocolException("Malformed $type frame", e)
    }
}

private fun decodeResponse(response: JsonObject): IncomingFrame.ControlResponse {
    val id = response.required("request_id")
    return when (val subtype = response.string("subtype")) {
        "success" -> IncomingFrame.ControlResponse(id, Result.success(response["response"] as? JsonObject ?: JsonObject(emptyMap())))
        "error" -> IncomingFrame.ControlResponse(id, Result.failure(ClaudeCodeRequestFailed(response.string("error") ?: "Request failed")))
        else -> throw ClaudeCodeProtocolException("Unknown control_response subtype '$subtype'")
    }
}

private fun decodeRequest(request: JsonObject): IncomingRequest {
    val subtype = request.string("subtype")
    return try {
        when (subtype) {
            "hook_callback" -> IncomingRequest.HookCallback(request.required("callback_id"), request.obj("input"), request.string("tool_use_id"))
            "can_use_tool" -> IncomingRequest.CanUseTool(request.required("tool_name"), request.obj("input"), request.string("tool_use_id"), request.string("blocked_path"), request.string("decision_reason"), request.mcpProvenance())
            "mcp_message" -> IncomingRequest.McpMessage(request.required("server_name"), request.obj("message"))
            else -> IncomingRequest.Unsupported(subtype, request, "unsupported subtype")
        }
    } catch (e: ClaudeCodeProtocolException) {
        IncomingRequest.Unsupported(subtype, request, e.message ?: "malformed")
    }
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.required(key: String): String = string(key) ?: throw ClaudeCodeProtocolException("Missing '$key'")

private fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: throw ClaudeCodeProtocolException("Missing object '$key'")

fun encodeRequest(requestId: String, request: ClaudeCodeRequest): String = buildJsonObject {
    put("type", "control_request")
    put("request_id", requestId)
    put("request", ClaudeCodeJson.encodeToJsonElement(ClaudeCodeRequest.serializer(), request))
}.toString()

fun encodeCancel(requestId: String): String = buildJsonObject {
    put("type", "control_cancel_request")
    put("request_id", requestId)
}.toString()

fun encodeSuccess(requestId: String, body: JsonObject = JsonObject(emptyMap())): String = buildJsonObject {
    put("type", "control_response")
    put("response", buildJsonObject {
        put("subtype", "success")
        put("request_id", requestId)
        put("response", body)
    })
}.toString()

fun encodeError(requestId: String, error: String): String = buildJsonObject {
    put("type", "control_response")
    put("response", buildJsonObject {
        put("subtype", "error")
        put("request_id", requestId)
        put("error", error)
    })
}.toString()

fun encodeUserInput(text: String, sessionId: String, uuid: String): String = buildJsonObject {
    put("type", "user")
    put("uuid", uuid)
    put("session_id", sessionId)
    put("parent_tool_use_id", JsonNull)
    put("message", buildJsonObject {
        put("role", "user")
        put("content", text)
    })
}.toString()
