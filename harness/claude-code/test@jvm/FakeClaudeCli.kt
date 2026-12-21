package kinuvo.harness.claudecode

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.system.exitProcess

/** A scripted stand-in for the `claude` CLI, launched as a real process by the tests; argument 0 picks the script. */
fun main(args: Array<String>) {
    val input = System.`in`.bufferedReader()
    fun emit(line: String) {
        System.out.println(line)
        System.out.flush()
    }
    fun read(): JsonObject? = input.readLine()?.let(::json)
    fun answerInitialize(hooksApplied: Boolean = true) {
        val request = read() ?: exitProcess(3)
        val body = if (hooksApplied) VERIFIED_INITIALIZE_RESPONSE else VERIFIED_INITIALIZE_RESPONSE.replace("\"hooks_applied\": true", "\"hooks_applied\": false")
        emit(successFrame(request["request_id"]!!.jsonPrimitive.content, json(body).toString()))
    }

    when (args.firstOrNull()) {
        "turn" -> {
            answerInitialize()
            read()
            emit(SYSTEM_INIT)
            emit(HOOK_CALLBACK)
            val reply = read() ?: exitProcess(3)
            emit(buildJsonObject {
                put("type", "system")
                put("subtype", "echo")
                put("frame", reply)
            }.toString())
            emit(ASSISTANT)
            emit("""{"type":"future_message","payload":1}""")
            emit(RESULT)
        }
        "session" -> fakeSession(input, ::emit)
        "no-hooks" -> {
            answerInitialize(hooksApplied = false)
            input.readLine()
        }
        "die-on-request" -> {
            answerInitialize()
            read()
            System.err.println("fatal: boom")
            System.err.flush()
        }
        "malformed" -> {
            answerInitialize()
            emit("this is not json")
            input.readLine()
        }
        "oversized" -> {
            answerInitialize()
            emit("x".repeat(4096))
            input.readLine()
        }
        "child" -> {
            answerInitialize()
            val child = ProcessBuilder("sleep", "600").start()
            emit(buildJsonObject {
                put("type", "system")
                put("subtype", "child")
                put("pid", JsonPrimitive(child.pid()))
            }.toString())
            input.readLine()
        }
        else -> exitProcess(2)
    }
    exitProcess(0)
}
