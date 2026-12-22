package kinuvo.harness.codex

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
        else -> exitProcess(2)
    }
    exitProcess(0)
}
