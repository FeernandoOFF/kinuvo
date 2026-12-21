package kinuvo.harness.claudecode

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

fun json(text: String): JsonObject = ClaudeCodeJson.parseToJsonElement(text).jsonObject

/** The `initialize` response recorded from CLI 2.1.341. */
const val VERIFIED_INITIALIZE_RESPONSE = """{
  "claude_code_version": "2.1.341",
  "current_permission_mode": "default",
  "hooks_applied": true,
  "hook_on_failure_supported": true,
  "other_hook_ask_outranks_host": true,
  "session_state": "idle",
  "capabilities": ["ui_surface_v1", "mcp_call_result_not_for_model_v1", "future_capability_v9"],
  "work_in_flight": {"background_tasks": 0, "session_crons": 0, "busy": false}
}"""

/** The `mcp_message` request recorded from CLI 2.1.341. */
const val VERIFIED_MCP_MESSAGE = """{
  "type": "control_request",
  "request_id": "51405aab-1cc0-4d6f-aebf-cfc82d80ac02",
  "flush": true,
  "request": {
    "subtype": "mcp_message",
    "server_name": "probe",
    "message": {
      "method": "initialize",
      "params": {
        "protocolVersion": "2025-11-25",
        "capabilities": {},
        "clientInfo": {"name": "claude-code", "title": "Claude Code", "version": "2.1.341"}
      },
      "jsonrpc": "2.0",
      "id": 0
    }
  }
}"""

const val HOOK_CALLBACK = """{"type":"control_request","request_id":"cli-1","request":{"subtype":"hook_callback","callback_id":"kinuvo-policy","input":{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"ls"},"tool_use_id":"tu1","session_id":"s1"},"tool_use_id":"tu1"}}"""

const val SYSTEM_INIT = """{"type":"system","subtype":"init","session_id":"s1","uuid":"u0","cwd":"/work","tools":["Bash","Read"],"mcp_servers":[{"name":"kinuvo","status":"connected"}],"model":"claude-opus-5","permissionMode":"default","claude_code_version":"2.1.341","apiKeySource":"none","slash_commands":[],"skills":[],"plugins":[],"output_style":"default","new_field":{"a":1}}"""

const val ASSISTANT = """{"type":"assistant","uuid":"u1","session_id":"s1","parent_tool_use_id":null,"message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5","content":[{"type":"thinking","thinking":"hmm","signature":"sig"},{"type":"text","text":"Listing."},{"type":"tool_use","id":"tu1","name":"Bash","input":{"command":"ls"}},{"type":"server_tool_use","id":"x"}],"stop_reason":"tool_use","usage":{"input_tokens":3,"output_tokens":4}}}"""

const val TOOL_RESULT = """{"type":"user","uuid":"u2","session_id":"s1","parent_tool_use_id":null,"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"tu1","content":"a.txt","is_error":false}]}}"""

const val STREAM_EVENT = """{"type":"stream_event","uuid":"u3","session_id":"s1","parent_tool_use_id":null,"event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}}"""

const val RESULT = """{"type":"result","subtype":"success","is_error":false,"result":"done","duration_ms":12,"duration_api_ms":10,"num_turns":1,"stop_reason":"end_turn","total_cost_usd":0.01,"usage":{"input_tokens":3,"output_tokens":4,"cache_creation_input_tokens":5,"cache_read_input_tokens":6,"server_tool_use":{"web_search_requests":0}},"modelUsage":{},"permission_denials":[],"uuid":"u4","session_id":"s1"}"""

const val RESULT_ERROR = """{"type":"result","subtype":"error_max_turns","is_error":true,"errors":["too many"],"num_turns":9,"usage":{"input_tokens":1,"output_tokens":1},"session_id":"s1"}"""

fun successFrame(requestId: String, body: String = "{}") =
    """{"type":"control_response","response":{"subtype":"success","request_id":"$requestId","response":$body}}"""

fun errorFrame(requestId: String, error: String) =
    """{"type":"control_response","response":{"subtype":"error","request_id":"$requestId","error":"$error"}}"""
