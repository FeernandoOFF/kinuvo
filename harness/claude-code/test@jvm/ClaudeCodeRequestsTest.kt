package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private fun hook(callback: String = POLICY_CALLBACK_ID, event: String = "PreToolUse") =
    IncomingRequest.HookCallback(callback, json("""{"hook_event_name":"$event"}"""), "tu1")

val ClaudeCodeRequestsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a PreToolUse hook is denied") {
        val output = DenyClaudeCodeRequests.hookCallback(hook())["hookSpecificOutput"]!!.jsonObject
        assertEquals("deny", output["permissionDecision"]!!.jsonPrimitive.content)
        assertEquals("PreToolUse", output["hookEventName"]!!.jsonPrimitive.content)
    }

    test("can_use_tool is denied without interrupting") {
        val reply = DenyClaudeCodeRequests.canUseTool(IncomingRequest.CanUseTool("Bash", JsonObject(emptyMap()), "tu1", null, null))
        assertEquals("deny", reply["behavior"]!!.jsonPrimitive.content)
        assertEquals("false", reply["interrupt"]!!.jsonPrimitive.content)
    }

    test("unknown callbacks, other hook events and MCP messages fail") {
        assertFailsWith<IllegalArgumentException> { DenyClaudeCodeRequests.hookCallback(hook(callback = "other")) }
        assertFailsWith<IllegalArgumentException> { DenyClaudeCodeRequests.hookCallback(hook(event = "PostToolUse")) }
        assertFailsWith<UnsupportedOperationException> { DenyClaudeCodeRequests.mcpMessage(IncomingRequest.McpMessage("s", JsonObject(emptyMap()))) }
    }
}
