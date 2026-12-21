package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

val ClaudeCodeCodecTest by testSuite {
    test("decodes the verified initialize response and ignores unknown fields") {
        val response = ClaudeCodeJson.decodeFromJsonElement(InitializeResponse.serializer(), json(VERIFIED_INITIALIZE_RESPONSE))
        assertEquals("2.1.341", response.claudeCodeVersion)
        assertEquals("default", response.currentPermissionMode)
        assertEquals(true, response.hooksApplied)
        assertEquals(true, response.hookOnFailureSupported)
        assertEquals("future_capability_v9", response.capabilities.last())
    }

    test("decodes the verified mcp_message request") {
        val frame = assertIs<IncomingFrame.ControlRequest>(decodeFrame(VERIFIED_MCP_MESSAGE))
        assertEquals("51405aab-1cc0-4d6f-aebf-cfc82d80ac02", frame.requestId)
        val request = assertIs<IncomingRequest.McpMessage>(frame.request)
        assertEquals("probe", request.serverName)
        assertEquals(JsonPrimitive("initialize"), request.message["method"])
    }

    test("decodes a hook_callback request") {
        val request = assertIs<IncomingRequest.HookCallback>(assertIs<IncomingFrame.ControlRequest>(decodeFrame(HOOK_CALLBACK)).request)
        assertEquals("kinuvo-policy", request.callbackId)
        assertEquals("tu1", request.toolUseId)
        assertEquals(JsonPrimitive("Bash"), request.input["tool_name"])
    }

    test("decodes can_use_tool") {
        val line = """{"type":"control_request","request_id":"c1","request":{"subtype":"can_use_tool","tool_name":"Edit","input":{"file_path":"a"},"tool_use_id":"t9","decision_reason":"mode","future":true}}"""
        val request = assertIs<IncomingRequest.CanUseTool>(assertIs<IncomingFrame.ControlRequest>(decodeFrame(line)).request)
        assertEquals("Edit", request.toolName)
        assertEquals("t9", request.toolUseId)
        assertEquals("mode", request.decisionReason)
        assertNull(request.blockedPath)
    }

    test("unknown and malformed request subtypes decode as unsupported") {
        for (request in listOf("""{"subtype":"elicitation","message":"m"}""", """{"subtype":"hook_callback"}""", """{}""")) {
            val frame = assertIs<IncomingFrame.ControlRequest>(decodeFrame("""{"type":"control_request","request_id":"q","request":$request}"""))
            assertIs<IncomingRequest.Unsupported>(frame.request)
        }
    }

    test("decodes control responses and cancels") {
        val success = assertIs<IncomingFrame.ControlResponse>(decodeFrame(successFrame("a", """{"k":1}""")))
        assertEquals("a", success.requestId)
        assertEquals(JsonPrimitive(1), success.result.getOrThrow()["k"])
        val empty = assertIs<IncomingFrame.ControlResponse>(decodeFrame("""{"type":"control_response","response":{"subtype":"success","request_id":"b"}}"""))
        assertEquals(0, empty.result.getOrThrow().size)
        val error = assertIs<IncomingFrame.ControlResponse>(decodeFrame(errorFrame("c", "nope")))
        assertEquals("nope", error.result.exceptionOrNull()?.message)
        assertEquals(IncomingFrame.ControlCancel("d"), decodeFrame("""{"type":"control_cancel_request","request_id":"d"}"""))
    }

    test("decodes system init") {
        val init = assertIs<OutputMessage.SystemInit>(assertIs<IncomingFrame.Output>(decodeFrame(SYSTEM_INIT)).message)
        assertEquals("s1", init.sessionId)
        assertEquals(listOf("Bash", "Read"), init.tools)
        assertEquals(McpServerStatus("kinuvo", "connected"), init.mcpServers.single())
        assertEquals("default", init.permissionMode)
        assertEquals("2.1.341", init.claudeCodeVersion)
    }

    test("decodes assistant content blocks and keeps unknown blocks") {
        val assistant = assertIs<OutputMessage.Assistant>(assertIs<IncomingFrame.Output>(decodeFrame(ASSISTANT)).message)
        val blocks = assistant.message.blocks
        assertEquals(ContentBlock.Thinking("hmm"), blocks[0])
        assertEquals(ContentBlock.Text("Listing."), blocks[1])
        assertEquals(ContentBlock.ToolUse("tu1", "Bash", json("""{"command":"ls"}""")), blocks[2])
        assertIs<ContentBlock.Unknown>(blocks[3])
    }

    test("decodes tool results from user messages") {
        val user = assertIs<OutputMessage.User>(assertIs<IncomingFrame.Output>(decodeFrame(TOOL_RESULT)).message)
        assertEquals(ContentBlock.ToolResult("tu1", JsonPrimitive("a.txt"), false), user.message.blocks.single())
    }

    test("decodes stream events") {
        val event = assertIs<OutputMessage.StreamEvent>(assertIs<IncomingFrame.Output>(decodeFrame(STREAM_EVENT)).message)
        assertEquals(JsonPrimitive("content_block_delta"), event.event["type"])
    }

    test("decodes results, including error subtypes") {
        val ok = assertIs<OutputMessage.Result>(assertIs<IncomingFrame.Output>(decodeFrame(RESULT)).message)
        assertEquals("success", ok.subtype)
        assertEquals(false, ok.isError)
        assertEquals(Usage(3, 4, 5, 6), ok.usage)
        assertEquals("s1", ok.sessionId)
        val failed = assertIs<OutputMessage.Result>(assertIs<IncomingFrame.Output>(decodeFrame(RESULT_ERROR)).message)
        assertEquals("error_max_turns", failed.subtype)
        assertEquals(true, failed.isError)
        assertEquals(listOf("too many"), failed.errors)
    }

    test("decodes the real initialize, hooks listing and settings responses") {
        fun body(frame: String) = assertIs<IncomingFrame.ControlResponse>(decodeFrame(frame)).result.getOrThrow()
        val initialize = ClaudeCodeJson.decodeFromJsonElement(InitializeResponse.serializer(), body(REAL_INITIALIZE))
        assertEquals("2.1.341", initialize.claudeCodeVersion)
        assertEquals(WorkInFlight(0, 0, false), initialize.workInFlight)
        assertEquals(true, initialize.hooksApplied)
        val listing = ClaudeCodeJson.decodeFromJsonElement(HooksListing.serializer(), body(REAL_HOOKS_LISTING))
        assertTrue(listing.hooks.isEmpty() && listing.events.isEmpty() && listing.policy.policyHookCount == 0)
        val settings = ClaudeCodeJson.decodeFromJsonElement(SettingsResponse.serializer(), body(REAL_SETTINGS))
        assertEquals("ok", settings.servedSettingsState)
        assertEquals(listOf("policySettings"), settings.sources.map { it.source })
        assertNull(settingsRefusal(settings))
    }

    test("decodes the real hook and permission requests with their provenance") {
        fun request(frame: String) = assertIs<IncomingFrame.ControlRequest>(decodeFrame(frame)).request
        val read = assertIs<IncomingRequest.HookCallback>(request(REAL_READ_HOOK_CALLBACK))
        assertEquals("kinuvo-policy", read.callbackId)
        assertEquals("toolu_01V8nprPqTxhHoooFdAzVLDX", read.toolUseId)
        assertEquals(JsonPrimitive("Read"), read.input["tool_name"])
        assertNull(read.input.mcpProvenance())
        val ask = assertIs<IncomingRequest.CanUseTool>(request(REAL_READ_CAN_USE_TOOL))
        assertEquals(read.toolUseId, ask.toolUseId)
        assertEquals(read.input["tool_input"], ask.input)
        assertNull(ask.mcpServer)
        val kinuvo = ClaudeCodeMcpProvenance("kinuvo", "dynamic")
        assertEquals(kinuvo, assertIs<IncomingRequest.HookCallback>(request(REAL_MCP_HOOK_CALLBACK)).input.mcpProvenance())
        val mcpAsk = assertIs<IncomingRequest.CanUseTool>(request(REAL_MCP_CAN_USE_TOOL))
        assertEquals("mcp__kinuvo__probe", mcpAsk.toolName)
        assertEquals(kinuvo, mcpAsk.mcpServer)
    }

    test("decodes the real mcp_status, interrupt and system init frames") {
        val status = ClaudeCodeJson.decodeFromJsonElement(McpStatusResponse.serializer(), assertIs<IncomingFrame.ControlResponse>(decodeFrame(REAL_MCP_STATUS)).result.getOrThrow()).mcpServers.single()
        assertEquals("kinuvo", status.name)
        assertEquals("connected", status.status)
        assertEquals("dynamic", status.source)
        assertEquals(JsonPrimitive("Bearer test-token"), (status.config?.get("headers") as JsonObject)["Authorization"])
        assertEquals(0, assertIs<IncomingFrame.ControlResponse>(decodeFrame(REAL_INTERRUPT_ACK)).result.getOrThrow()["still_queued"]?.let { (it as JsonArray).size })
        val result = assertIs<OutputMessage.Result>(assertIs<IncomingFrame.Output>(decodeFrame(REAL_INTERRUPT_RESULT)).message)
        assertEquals("error_during_execution", result.subtype)
        assertTrue(result.isError)
        val init = assertIs<OutputMessage.SystemInit>(assertIs<IncomingFrame.Output>(decodeFrame(REAL_SYSTEM_INIT)).message)
        assertEquals("99674eee-fbf5-4ee6-badb-4aebdd004f0d", init.sessionId)
        assertEquals("default", init.permissionMode)
        assertTrue(init.mcpServers.isEmpty())
    }

    test("unknown types and subtypes are not failures") {
        assertIs<IncomingFrame.Unknown>(decodeFrame("""{"type":"keep_alive"}"""))
        assertIs<IncomingFrame.Unknown>(decodeFrame("""{"type":"future_message","payload":1}"""))
        assertIs<IncomingFrame.Unknown>(decodeFrame("""{"nothing":true}"""))
        val status = assertIs<OutputMessage.Other>(assertIs<IncomingFrame.Output>(decodeFrame("""{"type":"system","subtype":"status","status":"compacting","session_id":"s1"}""")).message)
        assertEquals("status", status.subtype)
        assertEquals("s1", status.sessionId)
    }

    test("malformed frames are protocol failures") {
        for (line in listOf("not json", "[1]", """{"type":"result"}""", """{"type":"control_response","response":{"subtype":"success"}}""", """{"type":"control_request","request":{}}""")) {
            assertFailsWith<ClaudeCodeProtocolException>(line) { decodeFrame(line) }
        }
    }

    test("encodes the outgoing control requests") {
        assertEquals(
            json("""{"type":"control_request","request_id":"i","request":{"subtype":"initialize","hooks":{"PreToolUse":[{"matcher":".*","hookCallbackIds":["kinuvo-policy"],"timeout":30,"onFailure":"block"}]},"sdkMcpServers":["kinuvo"]}}"""),
            json(encodeRequest("i", ClaudeCodeRequest.Initialize(mapOf("PreToolUse" to listOf(HookMatcher(".*", listOf("kinuvo-policy"), 30, HookFailure.Block))), listOf("kinuvo")))),
        )
        assertEquals(json("""{"type":"control_request","request_id":"i","request":{"subtype":"interrupt"}}"""), json(encodeRequest("i", ClaudeCodeRequest.Interrupt)))
        assertEquals(json("""{"type":"control_request","request_id":"i","request":{"subtype":"get_settings"}}"""), json(encodeRequest("i", ClaudeCodeRequest.GetSettings)))
        assertEquals(json("""{"type":"control_request","request_id":"i","request":{"subtype":"set_permission_mode","mode":"plan"}}"""), json(encodeRequest("i", ClaudeCodeRequest.SetPermissionMode(ClaudeCodePermissionMode.Plan))))
        assertEquals(json("""{"type":"control_request","request_id":"i","request":{"subtype":"set_model","model":"m"}}"""), json(encodeRequest("i", ClaudeCodeRequest.SetModel("m"))))
        assertEquals(json("""{"type":"control_request","request_id":"i","request":{"subtype":"set_model"}}"""), json(encodeRequest("i", ClaudeCodeRequest.SetModel(null))))
    }

    test("encodes replies, cancels and user input") {
        assertEquals(json("""{"type":"control_response","response":{"subtype":"success","request_id":"r","response":{"a":1}}}"""), json(encodeSuccess("r", json("""{"a":1}"""))))
        assertEquals(json("""{"type":"control_response","response":{"subtype":"error","request_id":"r","error":"bad"}}"""), json(encodeError("r", "bad")))
        assertEquals(json("""{"type":"control_cancel_request","request_id":"r"}"""), json(encodeCancel("r")))
        assertEquals(
            json("""{"type":"user","uuid":"u","session_id":"s","parent_tool_use_id":null,"message":{"role":"user","content":"Hello"}}"""),
            json(encodeUserInput("Hello", "s", "u")),
        )
    }
}
