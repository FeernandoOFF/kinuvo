package kinuvo.protocol.mcp

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.agent.ConfigScope
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject

/** Messages are worded for the user. A sign-in or server failure the Server can't explain is `internal` with only a trace id. */
sealed class McpError(override val code: String, override val message: String) : OperationError {
    data class NoAgent(val id: AgentId) : McpError(WireErrorCode.NotFound, "No agent '$id'")
    data class NoServer(val name: String, val scope: ConfigScope? = null) : McpError(WireErrorCode.NotFound, "No MCP server '$name'" + scope?.let { " in ${it.name.lowercase()} config" }.orEmpty())
    data object NoApp : McpError(WireErrorCode.NotFound, "No MCP App for this call")
    data object NotInstalled : McpError(WireErrorCode.Unavailable, "MCP is not installed on this Server")
    data object AppsUnavailable : McpError(WireErrorCode.Unavailable, "MCP Apps are unavailable")
    /** The OAuth sign-in could not start or finish, e.g. the callback expired or the server refused; [reason] says what to do. */
    data class SignInFailed(val reason: String) : McpError(WireErrorCode.Unavailable, reason)
    /** The app's server, tool or resource changed since its result, or the Agent is busy; [reason] says what to try. */
    data class Conflict(val reason: String) : McpError(WireErrorCode.Conflict, reason)
    /** A server entry that can't be saved or signed in to; [reason] is worded for the user. */
    data class Invalid(val reason: String) : McpError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<McpError>(McpError::class, "mcp", WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.Conflict, WireErrorCode.InvalidParams)
}

object McpOperations : OperationFamily<McpError>(McpError, since = 9) {
    /** The Agent's MCP servers and the shared ones. */
    val List = query("mcp.list", AgentRef.serializer(), ListSerializer(McpServerInfo.serializer()), Management)
    val Save = command("mcp.save", SaveMcpParams.serializer(), McpServerInfo.serializer(), Retry.Idempotent, Management, sensitive = true)
    /** Never resent: without a scope it removes the server the Agent uses, so a late resend would remove the shared one it shadowed. */
    val Remove = command("mcp.remove", McpParams.serializer(), Unit.serializer(), Retry.Never, Management)
    /** Connects and lists the tools; a resend only connects again. */
    val Test = command("mcp.test", McpParams.serializer(), McpTestResult.serializer(), Retry.Idempotent, Management)
    /** Starts an OAuth sign-in to an HTTP MCP server. Never resent: each send starts another sign-in with its own state. */
    val Login = command("mcp.login", McpLoginParams.serializer(), McpLogin.serializer(), Retry.Never, Management)
    /** Never resent: the callback code is single-use, so a resend only fails. */
    val LoginComplete = command("mcp.loginComplete", McpLoginCompleteParams.serializer(), McpServerInfo.serializer(), Retry.Never, Management, sensitive = true)
    val Logout = command("mcp.logout", McpParams.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    /** The HTML of the MCP App a tool result shows. */
    val AppResource = query("apps.resource", McpAppRequest.serializer(), McpAppResource.serializer(), Device)
    /** Runs a tool of the app's own MCP server. Never resent: it can do anything the tool does, each time. */
    val AppCallTool = command("apps.callTool", McpAppToolRequest.serializer(), JsonObject.serializer(), Retry.Never, Device)
}
