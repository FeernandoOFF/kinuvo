package kinuvo.harness.claudecode

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.File
import kotlin.system.exitProcess

/**
 * A multi-turn `claude` stand-in; the prompt picks the turn: say-hello, say-second, use-tool, do-fail, do-crash, go-slow, result-then-eof, stay-silent.
 * Environment: FAKE_JOURNAL (file that records input, interrupts and init), FAKE_RESUME or FAKE_SESSION_ID (the id it reports), FAKE_INTERRUPT=ack-only (never ends an interrupted turn).
 * Like the real CLI it reports its session id only after the first input.
 */
internal fun fakeSession(input: BufferedReader, emit: (String) -> Unit) {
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

    val initialize = json(input.readLine() ?: exitProcess(3))
    val hooksApplied = System.getenv("FAKE_NO_HOOKS") == null
    emit(successFrame(initialize["request_id"]!!.jsonPrimitive.content, json(VERIFIED_INITIALIZE_RESPONSE.let { if (hooksApplied) it else it.replace("\"hooks_applied\": true", "\"hooks_applied\": false") }).toString()))

    var inited = false
    var interruptible = false
    var afterHook: (() -> Unit)? = null
    while (true) {
        val frame = json(input.readLine() ?: return)
        when (frame["type"]?.jsonPrimitive?.content) {
            "control_request" -> {
                val request = frame["request"]!!.jsonObject
                if (request["subtype"]?.jsonPrimitive?.content == "interrupt") {
                    record("interrupt")
                    emit(successFrame(frame["request_id"]!!.jsonPrimitive.content))
                    if (interruptible && System.getenv("FAKE_INTERRUPT") != "ack-only") {
                        interruptible = false
                        result(subtype = "error_during_execution", isError = true, errors = """["interrupted"]""")
                    }
                }
            }
            "control_response" -> afterHook?.let {
                afterHook = null
                val reply = frame["response"]!!.jsonObject["response"]?.jsonObject?.get("hookSpecificOutput")?.jsonObject
                record("hook:${reply?.get("permissionDecision")?.jsonPrimitive?.content}")
                it()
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
                    "use-tool" in prompt -> {
                        stream("""{"type":"message_start","message":{"id":"msg_t","role":"assistant"}}""")
                        stream("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"Bash","input":{}}}""")
                        stream("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"command\":"}}""")
                        stream("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\"ls\"}"}}""")
                        stream("""{"type":"content_block_stop","index":0}""")
                        assistant("msg_t", """{"type":"tool_use","id":"toolu_1","name":"Bash","input":{"command":"ls"}}""")
                        afterHook = {
                            emit("""{"type":"user","session_id":"$sid","uuid":"u-${next()}","parent_tool_use_id":null,"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"blocked by hook","is_error":true}]}}""")
                            assistant("msg_t2", """{"type":"text","text":"Blocked."}""")
                            result(text = "Blocked.")
                        }
                        emit(HOOK_CALLBACK.replace("\"tu1\"", "\"toolu_1\""))
                    }
                }
            }
        }
    }
}
