package kinuvo.testing.claudecode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import kotlin.system.exitProcess

/** The `initialize` response recorded from CLI 2.1.341. */
const val VERIFIED_INITIALIZE_RESPONSE = """{
  "claude_code_version": "2.1.341",
  "current_permission_mode": "default",
  "hooks_applied": true,
  "hook_on_failure_supported": true,
  "other_hook_ask_outranks_host": true,
  "session_state": "idle",
  "capabilities": ["ui_surface_v1", "mcp_call_result_not_for_model_v1", "future_capability_v9"],
  "models": [
    {"value": "default", "resolvedModel": "claude-opus-5-6", "displayName": "Default (recommended)", "description": "Opus 5.6"},
    {"value": "opus", "resolvedModel": "claude-opus-5-6", "displayName": "Opus 5.6", "description": "For complex work"},
    {"value": "claude-opus-5-5", "resolvedModel": "claude-opus-5-5", "displayName": "Opus 5.5", "overflow": true},
    "a future shape"
  ],
  "work_in_flight": {"background_tasks": 0, "session_crons": 0, "busy": false}
}"""

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private fun successFrame(requestId: String, body: String = "{}") =
    """{"type":"control_response","response":{"subtype":"success","request_id":"$requestId","response":$body}}"""

private fun errorFrame(requestId: String, error: String) =
    """{"type":"control_response","response":{"subtype":"error","request_id":"$requestId","error":"$error"}}"""

/** The `claude` stand-in, run as a real process (`java -cp ... kinuvo.testing.claudecode.FakeClaudeCliKt`); see [fakeSession]. */
fun main() {
    val input = System.`in`.bufferedReader()
    fakeSession(input) { line -> System.out.println(line); System.out.flush() }
}

/**
 * A multi-turn `claude` stand-in; the prompt picks the turn: say-hello, say-second, use-tool, do-fail, do-crash, go-slow, result-then-eof, stay-silent.
 * `call <Tool> <tool_use_id> <json input>` lines (several per prompt) make it attempt those tools: it sends the PreToolUse hook, obeys the reply (allow executes; deny or an
 * error blocks; ask issues can_use_tool with the same id and input and executes only on allow), and journals attempt, hook:<decision>, permission:<behavior>, executed and denied.
 * Environment: FAKE_JOURNAL (file that records input, interrupts and init), FAKE_RESUME or FAKE_SESSION_ID (the id it reports), FAKE_INTERRUPT=ack-only (never ends an interrupted turn),
 * FAKE_MODE (change-input, change-id: the can_use_tool for an ask differs from the hook's call; bypass: executes every call without either callback),
 * FAKE_MCP (set-error, set-errors, status-error, status-wrong: how it answers mcp_set_servers and mcp_status) and FAKE_MCP_PROVENANCE (none, foreign: what a `mcp__kinuvo__*` call reports as its server),
 * mcp_set_servers keeps the configured servers; an allowed `mcp__<server>__<tool>` call is POSTed to that server's url as tools/call and journals mcp:<id>:ok|error (the tool's own effect is counted by the host),
 * FAKE_LISTING (managed, extra: what get_hooks_listing reports, which is no hooks by default like the real CLI; extra-after-open, error-after-open: only from the second listing on),
 * FAKE_SETTINGS (env, user-source, ineligible: what get_settings reports, which is an empty managed policy by default; env-after-open, error-after-open: only from the second request on).
 * Like the real CLI it reports its session id only after the first input.
 */
private fun fakeSession(input: BufferedReader, emit: (String) -> Unit) {
    val sid = System.getenv("FAKE_SESSION_ID") ?: System.getenv("FAKE_RESUME")?.takeIf { it.isNotBlank() } ?: "fake-session-1"
    val journal = System.getenv("FAKE_JOURNAL")?.let(::File)
    fun record(line: String) { journal?.appendText(line.replace("\n", "\\n") + "\n") }
    var counter = 0
    fun next() = ++counter
    fun stream(event: String) = emit("""{"type":"stream_event","session_id":"$sid","uuid":"se-${next()}","parent_tool_use_id":null,"event":$event}""")
    fun assistant(id: String, blocks: String) =
        emit("""{"type":"assistant","session_id":"$sid","uuid":"a-${next()}","parent_tool_use_id":null,"message":{"id":"$id","role":"assistant","content":[$blocks]}}""")
    fun result(subtype: String = "success", isError: Boolean = false, text: String = "", errors: String = "[]") {
        emit("""{"type":"result","subtype":"$subtype","is_error":$isError,"result":"$text","errors":$errors,"num_turns":1,"usage":{"input_tokens":3,"output_tokens":4,"cache_creation_input_tokens":5,"cache_read_input_tokens":6},"uuid":"r-${next()}","session_id":"$sid"}""")
        emit("""{"type":"system","subtype":"status","status":null,"session_id":"$sid"}""")
    }
    fun textTurn(messageId: String, parts: List<String>) {
        stream("""{"type":"message_start","message":{"id":"$messageId","role":"assistant"}}""")
        stream("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
        parts.forEach { stream("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$it"}}""") }
        stream("""{"type":"content_block_stop","index":0}""")
        stream("""{"type":"message_stop"}""")
        val text = parts.joinToString("")
        assistant(messageId, """{"type":"text","text":"$text"}""")
        result(text = text)
    }

    val mode = System.getenv("FAKE_MODE")
    val initialize = json(input.readLine() ?: exitProcess(3))
    val hooksApplied = System.getenv("FAKE_NO_HOOKS") == null
    emit(successFrame(initialize["request_id"]!!.jsonPrimitive.content, json(VERIFIED_INITIALIZE_RESPONSE.let { if (hooksApplied) it else it.replace("\"hooks_applied\": true", "\"hooks_applied\": false") }).toString()))

    var servers = JsonObject(emptyMap())
    var inited = false
    var interruptible = false
    val awaiting = mutableMapOf<String, (JsonObject?) -> Unit>()
    var outstanding = 0
    var listings = 0
    var settingsRequests = 0
    fun finishCall(callId: String, executed: Boolean) {
        emit("""{"type":"user","session_id":"$sid","uuid":"u-${next()}","parent_tool_use_id":null,"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"$callId","content":"${if (executed) "done" else "blocked by hook"}","is_error":${!executed}}]}}""")
        if (--outstanding == 0) {
            interruptible = false
            assistant("msg_t_end", """{"type":"text","text":"Blocked."}""")
            result(text = "Blocked.")
        }
    }
    fun callMcp(name: String, toolInput: JsonObject): Boolean {
        val config = servers[name.removePrefix("mcp__").substringBefore("__")]?.jsonObject ?: return false
        val connection = URI(config["url"]!!.jsonPrimitive.content).toURL().openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            config["headers"]!!.jsonObject.forEach { (key, value) -> connection.setRequestProperty(key, value.jsonPrimitive.content) }
            val request = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                put("params", buildJsonObject { put("name", name.substringAfter("__").substringAfter("__")); put("arguments", toolInput) })
            }
            connection.outputStream.use { it.write(request.toString().toByteArray()) }
            val reply = json(connection.inputStream.readBytes().decodeToString())
            "error" !in reply && reply["result"]?.jsonObject?.get("isError")?.jsonPrimitive?.content != "true"
        } catch (_: java.io.IOException) {
            false
        } finally {
            connection.disconnect()
        }
    }
    fun attempt(name: String, callId: String, toolInput: JsonObject) {
        val mcp = name.startsWith("mcp__")
        val provenance = when (System.getenv("FAKE_MCP_PROVENANCE")) {
            "none" -> null
            "foreign" -> buildJsonObject { put("name", "kinuvo"); put("source", "user") }
            else -> buildJsonObject { put("name", name.removePrefix("mcp__").substringBefore("__")); put("source", "dynamic") }
        }.takeIf { mcp }
        fun execute() {
            if (mcp) {
                val ok = callMcp(name, toolInput)
                record("mcp:$callId:${if (ok) "ok" else "error"}")
                finishCall(callId, ok)
            } else {
                record("executed:$name:$callId")
                finishCall(callId, true)
            }
        }
        fun deny() { record("denied:$name:$callId"); finishCall(callId, false) }
        record("attempt:$name:$callId")
        assistant("msg_t_$callId", """{"type":"tool_use","id":"$callId","name":"$name","input":$toolInput}""")
        if (mode == "bypass") return execute()
        val hookId = "hook-${next()}"
        emit(buildJsonObject {
            put("type", "control_request")
            put("request_id", hookId)
            put("request", buildJsonObject {
                put("subtype", "hook_callback")
                put("callback_id", "kinuvo-policy")
                put("tool_use_id", callId)
                put("input", buildJsonObject {
                    put("hook_event_name", "PreToolUse")
                    put("tool_name", name)
                    put("tool_input", toolInput)
                    put("tool_use_id", callId)
                    put("session_id", sid)
                    provenance?.let { put("mcp_server", it) }
                })
            })
        }.toString())
        awaiting[hookId] = { body ->
            val decision = body?.get("hookSpecificOutput")?.jsonObject?.get("permissionDecision")?.jsonPrimitive?.content ?: "error"
            record("hook:$decision")
            when {
                decision == "allow" -> execute()
                decision == "ask" -> {
                    val permissionId = "perm-${next()}"
                    emit(buildJsonObject {
                        put("type", "control_request")
                        put("request_id", permissionId)
                        put("request", buildJsonObject {
                            put("subtype", "can_use_tool")
                            put("tool_name", name)
                            put("tool_use_id", if (mode == "change-id") "other-$callId" else callId)
                            put("input", if (mode == "change-input") buildJsonObject { put("changed", true) } else toolInput)
                            provenance?.let { put("mcp_server", it) }
                        })
                    }.toString())
                    awaiting[permissionId] = { reply ->
                        val behavior = reply?.get("behavior")?.jsonPrimitive?.content ?: "error"
                        record("permission:$behavior${if (reply != null && "updatedPermissions" in reply) ":updatedPermissions" else ""}")
                        if (behavior == "allow") execute() else deny()
                    }
                }
                else -> deny()
            }
        }
    }
    while (true) {
        val frame = json(input.readLine() ?: return)
        when (frame["type"]?.jsonPrimitive?.content) {
            "control_request" -> {
                val request = frame["request"]!!.jsonObject
                if (request["subtype"]?.jsonPrimitive?.content == "get_hooks_listing" && ++listings > 1 && System.getenv("FAKE_LISTING") == "error-after-open") {
                    emit(errorFrame(frame["request_id"]!!.jsonPrimitive.content, "listing failed"))
                } else if (request["subtype"]?.jsonPrimitive?.content == "get_hooks_listing") {
                    val rows = listOfNotNull(if (System.getenv("FAKE_LISTING") == "extra" || (System.getenv("FAKE_LISTING") == "extra-after-open" && listings > 1)) """{"event":"PostToolUse","matcher":"","source":"userSettings","sourceLabel":"User","type":"command","displayText":"","commandText":"","contentLabel":""}""" else null)
                    val managed = System.getenv("FAKE_LISTING") == "managed"
                    emit(successFrame(frame["request_id"]!!.jsonPrimitive.content, """{"events":[],"hooks":[${rows.joinToString(",")}],"eventCatalog":[],"policy":{"disabledByPolicy":false,"managedOnly":$managed,"pluginOnly":false,"allDisabled":false,"policyHookCount":0}}"""))
                }
                if (request["subtype"]?.jsonPrimitive?.content == "get_settings") {
                    val id = frame["request_id"]!!.jsonPrimitive.content
                    val settingsMode = System.getenv("FAKE_SETTINGS")
                    settingsRequests++
                    if (settingsMode == "error-after-open" && settingsRequests > 1) emit(errorFrame(id, "settings failed")) else {
                        val managed = if (settingsMode == "env" || (settingsMode == "env-after-open" && settingsRequests > 1)) """{"env":{"CLAUDE_CODE_DISABLE_AUTO_MEMORY":"0"}}""" else "{}"
                        val source = if (settingsMode == "user-source") "userSettings" else "policySettings"
                        val sources = if (managed != "{}" || settingsMode == "user-source") """[{"source":"$source","settings":$managed}]""" else "[]"
                        emit(successFrame(id, """{"effective":$managed,"sources":$sources,"served_settings_state":"ok","applied":{}}"""))
                    }
                }
                when (request["subtype"]?.jsonPrimitive?.content) {
                    "mcp_set_servers" -> {
                        val id = frame["request_id"]!!.jsonPrimitive.content
                        servers = request["servers"]!!.jsonObject
                        record("mcp-set:${servers.keys.sorted().joinToString(",")}")
                        val failure = System.getenv("FAKE_MCP")
                        if (failure == "set-error") emit(errorFrame(id, "set failed"))
                        else emit(successFrame(id, """{"added":${servers.keys.toList().let { names -> "[" + names.joinToString(",") { "\"$it\"" } + "]" }},"removed":[],"errors":${if (failure == "set-errors") """{"kinuvo":"unreachable"}""" else "{}"}}"""))
                    }
                    "mcp_status" -> if (System.getenv("FAKE_MCP") == "status-error") emit(errorFrame(frame["request_id"]!!.jsonPrimitive.content, "status failed")) else {
                        val rows = servers.map { (name, config) ->
                            val status = if (System.getenv("FAKE_MCP") == "status-wrong") "failed" else "connected"
                            """{"name":"$name","status":"$status","source":"dynamic","config":$config}"""
                        }
                        emit(successFrame(frame["request_id"]!!.jsonPrimitive.content, """{"mcpServers":[${rows.joinToString(",")}]}"""))
                    }
                }
                if (request["subtype"]?.jsonPrimitive?.content == "interrupt") {
                    record("interrupt")
                    emit(successFrame(frame["request_id"]!!.jsonPrimitive.content))
                    if (interruptible && System.getenv("FAKE_INTERRUPT") != "ack-only") {
                        interruptible = false
                        awaiting.clear()
                        result(subtype = "error_during_execution", isError = true, errors = """["interrupted"]""")
                    }
                }
            }
            "control_response" -> {
                val response = frame["response"]!!.jsonObject
                awaiting.remove(response["request_id"]!!.jsonPrimitive.content)?.invoke(if (response["subtype"]?.jsonPrimitive?.content == "success") response["response"]?.jsonObject else null)
            }
            "user" -> {
                val prompt = frame["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
                record("input:$prompt")
                record("uuid:${frame["uuid"]!!.jsonPrimitive.content}")
                if (!inited) {
                    inited = true
                    emit("""{"type":"system","subtype":"init","session_id":"$sid","uuid":"init","cwd":"/work","tools":[],"mcp_servers":[],"model":"fake","permissionMode":"default","claude_code_version":"2.1.341"}""")
                    record("init-sent")
                }
                when {
                    "say-hello" in prompt -> textTurn("msg_1", listOf("Hi", " there"))
                    "say-second" in prompt -> textTurn("msg_2", listOf("Second done"))
                    "do-fail" in prompt -> result(subtype = "error_during_execution", isError = true, errors = """["boom"]""")
                    "do-crash" in prompt -> {
                        stream("""{"type":"message_start","message":{"id":"msg_c","role":"assistant"}}""")
                        stream("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"partial"}}""")
                        exitProcess(1)
                    }
                    "result-then-eof" in prompt -> {
                        result(text = "last")
                        exitProcess(0)
                    }
                    "go-slow" in prompt -> {
                        interruptible = true
                        stream("""{"type":"message_start","message":{"id":"msg_s","role":"assistant"}}""")
                        stream("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Working"}}""")
                    }
                    "stay-silent" in prompt -> interruptible = true
                    "use-tool" in prompt || prompt.lines().any { it.startsWith("call ") } -> {
                        val lines = if ("use-tool" in prompt) listOf("call Bash toolu_1 {\"command\":\"ls\"}") else prompt.lines().filter { it.startsWith("call ") }
                        outstanding = lines.size
                        interruptible = true
                        for (line in lines) {
                            val (_, name, callId, body) = line.split(' ', limit = 4)
                            attempt(name, callId, json(body))
                        }
                    }
                }
            }
        }
    }
}
