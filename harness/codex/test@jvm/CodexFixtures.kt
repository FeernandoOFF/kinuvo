package kinuvo.harness.codex

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

fun json(text: String): JsonObject = CodexJson.parseToJsonElement(text).jsonObject

/** A recorded frame: the client's or the server's. */
data class Recorded(val fromServer: Boolean, val line: String)

/** Frames recorded from codex 0.178.0 with account, home path and installation values removed or replaced. */
fun fixture(name: String): List<Recorded> {
    val text = checkNotNull(Recorded::class.java.getResourceAsStream("/fixtures/$name.jsonl")) { "Missing fixture $name" }.readBytes().decodeToString()
    return text.lines().filter { it.isNotBlank() }.map { line ->
        val entry = json(line)
        Recorded(entry["direction"].toString() == "\"server\"", entry["message"].toString())
    }
}

const val COMMAND_APPROVAL = """{"id":0,"method":"item/commandExecution/requestApproval","params":{"kind":"command","threadId":"t1","turnId":"u1","itemId":"i1","startedAtMs":1,"environmentId":"local","command":"/bin/zsh -c 'cat a.txt'","cwd":"/work","availableDecisions":["accept","cancel"]}}"""

const val FILE_APPROVAL = """{"id":"p-7","method":"item/fileChange/requestApproval","params":{"threadId":"t1","turnId":"u1","itemId":"i2","startedAtMs":1,"reason":"write"}}"""

const val FILE_APPROVAL_WITH_ROOT = """{"id":"p-9","method":"item/fileChange/requestApproval","params":{"threadId":"t1","turnId":"u1","itemId":"i3","startedAtMs":1,"reason":"write","grantRoot":"/work"}}"""
