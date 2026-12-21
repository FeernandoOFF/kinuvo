package kinuvo.harness.claudecode

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val POLICY_CALLBACK_ID = "kinuvo-policy"

internal val PolicyHooks = mapOf("PreToolUse" to listOf(HookMatcher(".*", listOf(POLICY_CALLBACK_ID), 30, HookFailure.Block)))

private const val DENIED = "Tool calls are not available in this session"

/** Refuses every tool request; the seam where the policy gate replaces it. A malformed or unknown callback fails, which the hook's `onFailure: block` turns into a block. */
object DenyClaudeCodeRequests : ClaudeCodeRequestHandler {
    override suspend fun hookCallback(request: IncomingRequest.HookCallback): JsonObject {
        require(request.callbackId == POLICY_CALLBACK_ID) { "Unknown callback '${request.callbackId}'" }
        val event = (request.input["hook_event_name"] as? JsonPrimitive)?.content
        require(event == "PreToolUse") { "Unexpected hook event '$event'" }
        return buildJsonObject {
            put("hookSpecificOutput", buildJsonObject {
                put("hookEventName", "PreToolUse")
                put("permissionDecision", "deny")
                put("permissionDecisionReason", DENIED)
            })
        }
    }

    override suspend fun canUseTool(request: IncomingRequest.CanUseTool): JsonObject = buildJsonObject {
        put("behavior", "deny")
        put("message", DENIED)
        put("interrupt", false)
    }

    override suspend fun mcpMessage(request: IncomingRequest.McpMessage): JsonObject = throw UnsupportedOperationException("MCP servers are not available in this session")
}
