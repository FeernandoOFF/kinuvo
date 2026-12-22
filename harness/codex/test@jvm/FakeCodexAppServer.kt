package kinuvo.harness.codex

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.system.exitProcess

/** A scripted stand-in for `codex app-server`, launched as a real process by the tests; argument 0 picks the script. */
fun main(args: Array<String>) {
    val input = System.`in`.bufferedReader()
    fun emit(line: String) {
        System.out.println(line)
        System.out.flush()
    }
    fun read(): JsonObject? = input.readLine()?.let(::json)
    fun answer(request: JsonObject, result: String = "{}") =
        emit("""{"id":${request["id"]},"result":$result}""")
    fun handshake() {
        val initialize = read() ?: exitProcess(3)
        answer(initialize, """{"userAgent":"fake/0.178.0 (test)","codexHome":"/home/someone/.codex"}""")
        read() ?: exitProcess(3)
    }

    when (args.firstOrNull()) {
        "turn" -> {
            handshake()
            emit("""{"method":"item/agentMessage/delta","params":{"threadId":"t1","turnId":"u1","itemId":"m1","delta":"Hi"}}""")
            emit("""{"method":"future/notification","params":{"x":1}}""")
            emit(COMMAND_APPROVAL)
            emit(FILE_APPROVAL)
            val received = List(3) { read() ?: exitProcess(3) }
            val replies = received.filter { "method" !in it }.sortedBy { it["id"].toString() }
            answer(received.single { "method" in it }, buildJsonObject { put("replies", JsonArray(replies)) }.toString())
        }
        "stderr-die" -> {
            handshake()
            System.err.println("Authorization: Bearer abc.def.ghi failed for /Users/someone/project")
            System.err.flush()
        }
        "malformed" -> {
            handshake()
            emit("not json")
            input.readLine()
        }
        "oversized" -> {
            handshake()
            emit("x".repeat(4096))
            input.readLine()
        }
        "child" -> {
            handshake()
            val child = ProcessBuilder("sleep", "600").start()
            answer(read() ?: exitProcess(3), """{"pid":${child.pid()}}""")
            input.readLine()
        }
        "session" -> session(input)
        else -> exitProcess(2)
    }
    exitProcess(0)
}

private fun journal(line: String) {
    System.getenv("FAKE_JOURNAL")?.let { File(it).appendText(line + "\n") }
}

private fun journalLines(): List<String> = System.getenv("FAKE_JOURNAL")?.let(::File)?.takeIf { it.exists() }?.readLines().orEmpty()

private const val THREAD_FIELDS = """"model":"gpt-fake","modelProvider":"openai","approvalPolicy":"untrusted","approvalsReviewer":"user","sandbox":{"type":"readOnly"},"instructionSources":[]"""

private fun item(thread: String, turn: String, event: String, body: String) = """{"method":"item/$event","params":{"threadId":"$thread","turnId":"$turn","item":$body}}"""

private fun turnCompleted(thread: String, turn: String, status: String, error: String? = null) =
    """{"method":"turn/completed","params":{"threadId":"$thread","turn":{"id":"$turn","status":"$status"${error?.let { ""","error":{"message":"$it"}""" }.orEmpty()}}}}"""

/**
 * A multi-turn `codex app-server` stand-in: initialize, account/read, thread/start or thread/resume, turn/start and turn/interrupt, journaled to
 * FAKE_JOURNAL. The prompt picks the turn: hello, command, patch, slow, stubborn, crash, silent, refuse, tool, replay, fail.
 */
private fun session(input: java.io.BufferedReader) {
    fun emit(line: String) {
        System.out.println(line)
        System.out.flush()
    }
    fun answer(request: JsonObject, result: String = "{}") = emit("""{"id":${request["id"]},"result":$result}""")
    var thread = ""
    var turn = ""
    var waiting: String? = null
    val signedIn = System.getenv("FAKE_SIGNED_OUT") == null
    val version = System.getenv("FAKE_VERSION") ?: "0.178.0"

    fun finish(status: String, error: String? = null) {
        emit(turnCompleted(thread, turn, status, error))
        waiting = null
    }

    fun script(prompt: String, request: JsonObject) {
        when {
            "silent" in prompt -> return
            "refuse" in prompt -> return emit("""{"id":${request["id"]},"error":{"code":-32000,"message":"Turn refused for sk-abcdefgh12345678"}}""")
            else -> answer(request, """{"turn":{"id":"$turn","status":"inProgress"}}""")
        }
        when {
            "crash" in prompt -> exitProcess(3)
            "hello" in prompt -> {
                emit(item(thread, turn, "started", """{"type":"reasoning","id":"r1","summary":[],"content":[]}"""))
                emit("""{"method":"item/reasoning/summaryTextDelta","params":{"threadId":"$thread","turnId":"$turn","itemId":"r1","delta":"Greeting","summaryIndex":0}}""")
                emit(item(thread, turn, "completed", """{"type":"reasoning","id":"r1","summary":["Greeting"],"content":[]}"""))
                emit(item(thread, turn, "started", """{"type":"agentMessage","id":"m1","text":""}"""))
                emit("""{"method":"item/agentMessage/delta","params":{"threadId":"$thread","turnId":"$turn","itemId":"m1","delta":"Hi "}}""")
                emit("""{"method":"item/agentMessage/delta","params":{"threadId":"$thread","turnId":"$turn","itemId":"m1","delta":"there"}}""")
                emit(item(thread, turn, "completed", """{"type":"agentMessage","id":"m1","text":"Hi there"}"""))
                emit("""{"method":"thread/tokenUsage/updated","params":{"threadId":"$thread","turnId":"$turn","tokenUsage":{"last":{"inputTokens":10,"outputTokens":4},"total":{"inputTokens":10,"outputTokens":4}}}}""")
                finish("completed")
            }
            "command" in prompt -> {
                emit(item(thread, turn, "started", """{"type":"commandExecution","id":"c1","command":"ls","cwd":"/work","status":"inProgress"}"""))
                emit("""{"id":"ap-1","method":"item/commandExecution/requestApproval","params":{"kind":"command","threadId":"$thread","turnId":"$turn","itemId":"c1","command":"ls","cwd":"/work","availableDecisions":${System.getenv("FAKE_DECISIONS") ?: """["accept","decline","cancel"]"""}}}""")
                waiting = "command"
            }
            "patch" in prompt -> {
                emit(item(thread, turn, "started", """{"type":"fileChange","id":"f1","status":"inProgress","changes":[{"path":"a.txt","diff":"+x","kind":{"type":"add"}}]}"""))
                emit("""{"id":"ap-2","method":"item/fileChange/requestApproval","params":{"threadId":"$thread","turnId":"$turn","itemId":"f1","reason":"write"}}""")
                waiting = "patch"
            }
            "tool" in prompt -> emit(item(thread, turn, "started", """{"type":"mcpToolCall","id":"x1","server":"other","tool":"t","status":"inProgress"}"""))
            "replay" in prompt -> {
                val done = item(thread, turn, "completed", """{"type":"agentMessage","id":"m1","text":"Once"}""")
                emit(item(thread, turn, "started", """{"type":"agentMessage","id":"m1","text":""}"""))
                emit(done)
                emit(done)
                emit(turnCompleted(thread, turn, "completed"))
                emit(turnCompleted(thread, turn, "completed"))
            }
            "fail" in prompt -> finish("failed", "Quota exceeded for sk-abcdefgh12345678")
            "slow" in prompt || "stubborn" in prompt -> {
                emit(item(thread, turn, "started", """{"type":"agentMessage","id":"m1","text":""}"""))
                emit("""{"method":"item/agentMessage/delta","params":{"threadId":"$thread","turnId":"$turn","itemId":"m1","delta":"Working"}}""")
                waiting = if ("stubborn" in prompt) "stubborn" else "slow"
            }
            else -> finish("completed")
        }
    }

    while (true) {
        val frame = input.readLine()?.let(::json) ?: return
        val method = (frame["method"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        if (method == null) {
            val decision = ((frame["result"] as? JsonObject)?.get("decision") as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (waiting == "command" || waiting == "patch") {
                journal("decision:$decision")
                val tool = if (waiting == "command") """{"type":"commandExecution","id":"c1","command":"ls","cwd":"/work","status":"declined"}""" else """{"type":"fileChange","id":"f1","status":"declined","changes":[{"path":"a.txt","diff":"+x","kind":{"type":"add"}}]}"""
                emit(item(thread, turn, "completed", tool))
                emit(item(thread, turn, "completed", """{"type":"agentMessage","id":"m2","text":"Not allowed"}"""))
                finish("completed")
            }
            continue
        }
        when (method) {
            "initialize" -> {
                if (System.getenv("FAKE_DIE_EARLY") != null) exitProcess(4)
                answer(frame, """{"userAgent":"fake/$version (test)","codexHome":"${System.getenv("CODEX_HOME")}"}""")
            }
            "account/read" -> answer(frame, if (signedIn) """{"requiresOpenaiAuth":true,"account":{"type":"chatgpt"}}""" else """{"requiresOpenaiAuth":true,"account":null}""")
            "thread/start" -> {
                thread = "thread-${journalLines().count { it == "start" } + 1}"
                journal("start")
                answer(frame, """{"thread":{"id":"$thread"},$THREAD_FIELDS}""")
            }
            "thread/resume" -> {
                thread = (frame["params"] as JsonObject)["threadId"].toString().trim('"')
                journal("resume $thread")
                if (!journalLines().contains("start") ) emit("""{"id":${frame["id"]},"error":{"code":-32000,"message":"no rollout found"}}""") else answer(frame, """{"thread":{"id":"$thread"},$THREAD_FIELDS}""")
            }
            "turn/start" -> {
                turn = "turn-${journalLines().count { it.startsWith("prompt ") } + 1}"
                val prompt = ((frame["params"] as JsonObject)["input"] as JsonArray).first().let { (it as JsonObject)["text"].toString().trim('"') }
                journal("prompt $prompt")
                script(prompt, frame)
            }
            "turn/interrupt" -> {
                journal("interrupt")
                answer(frame)
                if (waiting == "slow") {
                    finish("interrupted")
                }
            }
            else -> emit("""{"id":${frame["id"]},"error":{"code":-32601,"message":"Method not found"}}""")
        }
    }
}
