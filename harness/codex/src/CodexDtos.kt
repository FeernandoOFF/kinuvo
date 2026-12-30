package kinuvo.harness.codex

import kinuvo.protocol.execution.HarnessModel
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

// The v2 app-server subset the adapter uses, from the schemas of codex 0.178.0. Unknown fields are ignored and optional ones default.

@Serializable
data class CodexClientInfo(val name: String, val version: String, val title: String? = null)

@Serializable
data class CodexCapabilities(val experimentalApi: Boolean, val requestAttestation: Boolean)

@Serializable
internal data class InitializeParams(val clientInfo: CodexClientInfo, val capabilities: CodexCapabilities)

@Serializable
data class InitializeResponse(
    val userAgent: String,
    val codexHome: String? = null,
    val platformFamily: String? = null,
    val platformOs: String? = null,
) {
    val version: CodexVersion? get() = CodexVersion.parse(userAgent.substringAfter('/', ""))
}

/** The signed-in account's kind only; the account, email and workspace are never decoded. */
@Serializable
data class AccountReadResponse(val requiresOpenaiAuth: Boolean = true, val account: AccountKind? = null) {
    val needsSignIn get() = requiresOpenaiAuth && account == null
}

@Serializable
data class AccountKind(val type: String)

@Serializable
internal data class AccountReadParams(val refreshToken: Boolean)

@Serializable
internal data class ModelListParams(val cursor: String? = null)

@Serializable
internal data class ModelListResponse(val data: List<CodexModel>, val nextCursor: String? = null)

@Serializable
internal data class CodexModel(val model: String, val displayName: String? = null, val description: String? = null, val hidden: Boolean = false, val isDefault: Boolean = false)

internal fun List<CodexModel>.offered() = filter { !it.hidden }.map { HarnessModel(it.model, it.displayName ?: it.model, it.description, it.isDefault) }

@Serializable
internal data class ConfigReadParams(val includeLayers: Boolean, val cwd: String? = null)

@Serializable
data class ConfigReadResponse(val config: JsonObject, val origins: JsonObject = JsonObject(emptyMap()), val layers: List<JsonElement>? = null)

@Serializable
data class ConfigRequirementsResponse(val requirements: JsonObject? = null, val supportsIndependentSpeedModes: Boolean? = null)

@Serializable
internal data class HooksListParams(val cwds: List<String>)

@Serializable
data class HooksListResponse(val data: List<HooksEntry>)

@Serializable
data class HooksEntry(val cwd: String, val hooks: List<HookMetadata> = emptyList(), val warnings: List<JsonElement> = emptyList(), val errors: List<JsonElement> = emptyList())

@Serializable
data class HookMetadata(
    val key: String,
    val eventName: String,
    val handlerType: String? = null,
    val command: String? = null,
    val matcher: String? = null,
    val timeoutSec: Int? = null,
    val source: String? = null,
    val sourcePath: String? = null,
    val enabled: Boolean = false,
    val isManaged: Boolean = false,
    val currentHash: String? = null,
    val trustStatus: String? = null,
    @SerialName("async") val isAsync: Boolean = false,
)

@Serializable
internal data class McpStatusParams(val threadId: String? = null, val cursor: String? = null, val limit: Int? = null)

@Serializable
internal data class McpStatusPage(val data: List<McpServerStatus>, val nextCursor: String? = null)

@Serializable
data class McpServerStatus(
    val name: String,
    val tools: JsonObject = JsonObject(emptyMap()),
    val authStatus: String? = null,
    val runtimeStatus: String? = null,
    val toolsError: String? = null,
    val httpUrl: String? = null,
)

@Serializable
data class ThreadStartParams(
    val model: String? = null,
    val modelProvider: String? = null,
    val cwd: String? = null,
    val approvalPolicy: JsonElement? = null,
    val approvalsReviewer: String? = null,
    val sandbox: String? = null,
    val baseInstructions: String? = null,
    val developerInstructions: String? = null,
    val config: JsonObject? = null,
    val ephemeral: Boolean? = null,
    val allowProviderModelFallback: Boolean? = null,
)

@Serializable
data class ThreadResumeParams(
    val threadId: String,
    val model: String? = null,
    val modelProvider: String? = null,
    val cwd: String? = null,
    val approvalPolicy: JsonElement? = null,
    val approvalsReviewer: String? = null,
    val sandbox: String? = null,
    val baseInstructions: String? = null,
    val developerInstructions: String? = null,
    val config: JsonObject? = null,
)

/** The effective settings Codex applied to a started or resumed thread, to verify against what was asked for. */
@Serializable
data class ThreadResponse(
    val thread: CodexThread,
    val model: String,
    val modelProvider: String,
    val cwd: String? = null,
    val approvalPolicy: JsonElement? = null,
    val approvalsReviewer: String? = null,
    val sandbox: JsonElement? = null,
    val instructionSources: List<JsonElement> = emptyList(),
    val activePermissionProfile: JsonElement? = null,
)

@Serializable
data class CodexThread(val id: String, val ephemeral: Boolean = false, val cwd: String? = null, val cliVersion: String? = null, val environments: List<JsonElement>? = null)

@Serializable
data class CodexUserInput(val type: String, val text: String, @SerialName("text_elements") val textElements: List<JsonElement>) {
    companion object {
        fun text(text: String) = CodexUserInput("text", text, emptyList())
    }
}

@Serializable
data class TurnStartParams(
    val threadId: String,
    val input: List<CodexUserInput>,
    val model: String? = null,
    val effort: String? = null,
    val cwd: String? = null,
    val approvalPolicy: JsonElement? = null,
    val approvalsReviewer: String? = null,
)

@Serializable
data class TurnStartResponse(val turn: CodexTurn)

@Serializable
internal data class TurnInterruptParams(val threadId: String, val turnId: String)

@Serializable
data class CodexTurn(val id: String, val status: String, val error: CodexTurnError? = null)

@Serializable
data class CodexTurnError(val message: String, val additionalDetails: String? = null)

/** A thread item of any type; the fields of the other types are null, and an unknown type is kept with its [type]. */
@Serializable
data class CodexItem(
    val type: String,
    val id: String,
    val text: String? = null,
    val phase: String? = null,
    val command: String? = null,
    val cwd: String? = null,
    val status: String? = null,
    val aggregatedOutput: String? = null,
    val exitCode: Int? = null,
    val commandActions: List<JsonElement> = emptyList(),
    val changes: List<CodexFileChange> = emptyList(),
    val server: String? = null,
    val tool: String? = null,
    val arguments: JsonElement? = null,
    val result: JsonElement? = null,
    val error: JsonElement? = null,
    val summary: List<String> = emptyList(),
    val content: List<JsonElement> = emptyList(),
)

@Serializable
data class CodexFileChange(val path: String, val diff: String = "", val kind: JsonObject? = null)

@Serializable
data class ItemNotification(val threadId: String, val turnId: String, val item: CodexItem)

/** `item/agentMessage/delta`, `item/commandExecution/outputDelta`, `item/fileChange/outputDelta` and the reasoning deltas. */
@Serializable
data class DeltaNotification(val threadId: String, val turnId: String, val itemId: String, val delta: String, val summaryIndex: Int? = null, val contentIndex: Int? = null)

@Serializable
data class TurnNotification(val threadId: String, val turn: CodexTurn)

@Serializable
data class TurnDiffNotification(val threadId: String, val turnId: String, val diff: String)

@Serializable
data class TokenBreakdown(val inputTokens: Long = 0, val cachedInputTokens: Long = 0, val outputTokens: Long = 0, val reasoningOutputTokens: Long = 0, val totalTokens: Long = 0)

@Serializable
data class TokenUsage(val last: TokenBreakdown, val total: TokenBreakdown, val modelContextWindow: Long? = null)

@Serializable
data class TokenUsageNotification(val threadId: String, val turnId: String, val tokenUsage: TokenUsage)

@Serializable
data class ErrorNotification(val threadId: String, val turnId: String, val error: CodexTurnError, val willRetry: Boolean = false)

@Serializable
internal data class ResolvedNotification(val requestId: JsonElement, val threadId: String? = null)

/** The streamed notifications the adapter reduces; everything else, including the legacy `codex/event/…`, is ignored. */
sealed interface CodexNotification {
    data class ItemStarted(val value: ItemNotification) : CodexNotification
    data class ItemCompleted(val value: ItemNotification) : CodexNotification
    data class AgentMessageDelta(val value: DeltaNotification) : CodexNotification
    data class ReasoningDelta(val value: DeltaNotification, val summary: Boolean) : CodexNotification
    data class CommandOutputDelta(val value: DeltaNotification) : CodexNotification
    data class FileChangeDelta(val value: DeltaNotification) : CodexNotification
    data class TurnStarted(val value: TurnNotification) : CodexNotification
    data class TurnCompleted(val value: TurnNotification) : CodexNotification
    data class TurnDiff(val value: TurnDiffNotification) : CodexNotification
    data class TokenUsageUpdated(val value: TokenUsageNotification) : CodexNotification
    data class Error(val value: ErrorNotification) : CodexNotification
}

/** Null for an unsupported method; a supported method with unreadable params is a [CodexProtocolException]. */
internal fun decodeNotification(method: String, params: JsonElement?): CodexNotification? {
    fun <T> read(serializer: KSerializer<T>) = decodeParams(method, params, serializer)
    return when (method) {
        "item/started" -> CodexNotification.ItemStarted(read(ItemNotification.serializer()))
        "item/completed" -> CodexNotification.ItemCompleted(read(ItemNotification.serializer()))
        "item/agentMessage/delta" -> CodexNotification.AgentMessageDelta(read(DeltaNotification.serializer()))
        "item/reasoning/summaryTextDelta" -> CodexNotification.ReasoningDelta(read(DeltaNotification.serializer()), summary = true)
        "item/reasoning/textDelta" -> CodexNotification.ReasoningDelta(read(DeltaNotification.serializer()), summary = false)
        "item/commandExecution/outputDelta" -> CodexNotification.CommandOutputDelta(read(DeltaNotification.serializer()))
        "item/fileChange/outputDelta" -> CodexNotification.FileChangeDelta(read(DeltaNotification.serializer()))
        "turn/started" -> CodexNotification.TurnStarted(read(TurnNotification.serializer()))
        "turn/completed" -> CodexNotification.TurnCompleted(read(TurnNotification.serializer()))
        "turn/diff/updated" -> CodexNotification.TurnDiff(read(TurnDiffNotification.serializer()))
        "thread/tokenUsage/updated" -> CodexNotification.TokenUsageUpdated(read(TokenUsageNotification.serializer()))
        "error" -> CodexNotification.Error(read(ErrorNotification.serializer()))
        else -> null
    }
}

@Serializable
data class CommandApprovalRequest(
    val threadId: String,
    val turnId: String,
    val itemId: String,
    val kind: String? = null,
    val approvalId: String? = null,
    val environmentId: String? = null,
    val command: String? = null,
    val cwd: String? = null,
    val reason: String? = null,
    val commandActions: List<JsonElement> = emptyList(),
    val availableDecisions: List<JsonElement>? = null,
    val additionalPermissions: JsonElement? = null,
    val networkApprovalContext: JsonElement? = null,
)

/**
 * The request carries no patch; it is matched to the pending one by [itemId]. A [grantRoot] asks for writes under that root for the rest of the session and
 * the response cannot accept the change without it, so the connection declines such a request without asking the handler.
 */
@Serializable
data class FileChangeApprovalRequest(val threadId: String, val turnId: String, val itemId: String, val reason: String? = null, val grantRoot: String? = null)

/** A form an MCP server, or Codex itself before an MCP call (its [meta] says which), asks the owner to fill in. */
@Serializable
data class McpElicitationRequest(
    val threadId: String,
    val turnId: String? = null,
    val serverName: String,
    val mode: String? = null,
    val requestedSchema: JsonObject? = null,
    @SerialName("_meta") val meta: JsonObject? = null,
)

/** The only decisions Kinuvo sends: one-time acceptance, or a refusal that continues (decline) or ends the turn (cancel). */
enum class ApprovalDecision(val wire: String) { Accept("accept"), Decline("decline"), Cancel("cancel") }

/** Requests from the server; the legacy `execCommandApproval` and `applyPatchApproval`, permissions, user input, dynamic tools and token refresh are [Unsupported]. */
internal sealed interface CodexServerRequest {
    data class CommandApproval(val value: CommandApprovalRequest) : CodexServerRequest
    data class FileChangeApproval(val value: FileChangeApprovalRequest) : CodexServerRequest
    data class McpElicitation(val value: McpElicitationRequest) : CodexServerRequest
    data class Unsupported(val method: String) : CodexServerRequest
}

internal fun decodeServerRequest(method: String, params: JsonElement?): CodexServerRequest {
    fun <T> read(serializer: KSerializer<T>) = decodeParams(method, params, serializer)
    return when (method) {
        "item/commandExecution/requestApproval" -> CodexServerRequest.CommandApproval(read(CommandApprovalRequest.serializer()))
        "item/fileChange/requestApproval" -> CodexServerRequest.FileChangeApproval(read(FileChangeApprovalRequest.serializer()))
        "mcpServer/elicitation/request" -> CodexServerRequest.McpElicitation(read(McpElicitationRequest.serializer()))
        else -> CodexServerRequest.Unsupported(method)
    }
}

private fun <T> decodeParams(method: String, params: JsonElement?, serializer: KSerializer<T>): T = try {
    CodexJson.decodeFromJsonElement(serializer, params ?: throw CodexProtocolException("$method without params"))
} catch (e: SerializationException) {
    throw CodexProtocolException("Unreadable $method", e)
}
