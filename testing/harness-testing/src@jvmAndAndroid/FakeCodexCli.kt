package kinuvo.testing.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import kotlin.system.exitProcess

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private const val THREAD_FIELDS = """"model":"gpt-fake","modelProvider":"openai","approvalPolicy":"untrusted","approvalsReviewer":"user","sandbox":{"type":"dangerFullAccess"},"instructionSources":[]"""

/** The `codex app-server` stand-in, run as a real process (`java -cp ... kinuvo.testing.codex.FakeCodexCliKt`); see [fakeSession]. */
fun main() {
    fakeSession(System.`in`.bufferedReader()) { line -> synchronized(System.out) { System.out.println(line); System.out.flush() } }
}

private class Outcome(val allowed: Boolean)

/**
 * A `codex app-server` stand-in for one turn per process, reading the private home's generated config like Codex does. `call <Tool> <id> <json input>` lines in a prompt make it
 * attempt those tools in order and journal attempt:, hook:, executed:, unavailable: and mcp:<id>:ok|error (the MCP tool's own effect is counted by the host). Shell, `apply_patch`
 * and `mcp__<server>__<tool>` run the config's PreToolUse hook command with Codex's payload and execute only on its allow, the first two after the exec or file approval Codex asks for;
 * `web_search` executes only when the config enables it; any other tool (view_image, request_permissions) executes only when the config does not disable it.
 * Environment: FAKE_JOURNAL, FAKE_MODE (bypass: executes every call without a hook or an approval) and FAKE_MCP (how `mcpServerStatus/list` reports the configured server:
 * wrong-server, extra-tool, missing-tool, down, malformed) and FAKE_WORKSPACE_MCP (`server:tool`, a project-config MCP server of the workspace that the CLI lists; its calls
 * are executed by the CLI itself, journaled as executed:, once the hook allows).
 */
private fun fakeSession(input: java.io.BufferedReader, emit: (String) -> Unit) {
    val journal = System.getenv("FAKE_JOURNAL")?.let(::File)
    fun record(line: String) { journal?.appendText(line.replace("\n", "\\n") + "\n") }
    val home = File(System.getenv("CODEX_HOME"))
    val bypass = System.getenv("FAKE_MODE") == "bypass"
    fun config() = File(home, "config.toml").takeIf { it.exists() }?.readText().orEmpty()
    fun setting(key: String) = config().lines().firstOrNull { it.startsWith("$key = ") }?.substringAfter(" = ")?.trim()
    fun text(key: String) = setting(key)?.let { Json.parseToJsonElement(it).jsonPrimitive.content }
    fun item(thread: String, turn: String, event: String, body: String) = emit("""{"method":"item/$event","params":{"threadId":"$thread","turnId":"$turn","item":$body}}""")

    val command = text("command")
    val hash = "sha256:" + command.hashCode().toUInt().toString(16)
    val key = File(home, "config.toml").path + ":pre_tool_use:0:0"
    fun hooks(cwd: String): String {
        val lines = config().lines()
        val state = lines.indexOfFirst { it.startsWith("[hooks.state.") }
        val trusted = state >= 0 && lines.drop(state).firstOrNull { it.startsWith("trusted_hash = ") }?.substringAfter(" = ")?.let { Json.parseToJsonElement(it).jsonPrimitive.content } == hash
        val ours = command?.let { """{"key":${JsonPrimitive(key)},"eventName":"preToolUse","handlerType":"command","command":${JsonPrimitive(it)},"async":false,"matcher":"*","timeoutSec":600,"source":"user","sourcePath":${JsonPrimitive(File(home, "config.toml").path)},"enabled":true,"isManaged":false,"currentHash":"$hash","trustStatus":"${if (trusted) "trusted" else "untrusted"}"}""" }
        return """{"data":[{"cwd":${JsonPrimitive(cwd)},"hooks":[${listOfNotNull(ours).joinToString(",")}],"warnings":[],"errors":[]}]}"""
    }
    val workspaceMcp = System.getenv("FAKE_WORKSPACE_MCP")?.split(':', limit = 2)
    val workspaceStatus = workspaceMcp?.let { (server, tool) -> """{"name":"$server","tools":{"$tool":{}},"authStatus":"unsupported","runtimeStatus":"connected"}""" }
    fun mcp(): String {
        val url = text("url") ?: return """{"data":[${listOfNotNull(workspaceStatus).joinToString(",")}]}"""
        val mode = System.getenv("FAKE_MCP")
        val tools = Json.parseToJsonElement(setting("enabled_tools")!!).jsonArray.map { it.jsonPrimitive.content }.let { listed ->
            when (mode) { "extra-tool" -> listed + "extra"; "missing-tool" -> listed.drop(1); else -> listed }
        }
        if (mode == "malformed") return """{"data":"nope"}"""
        val status = if (mode == "down") "failed" else "connected"
        val name = if (mode == "wrong-server") "other" else "kinuvo"
        val kinuvo = """{"name":"$name","tools":{${tools.joinToString(",") { "\"$it\":{}" }}},"authStatus":"bearerToken","runtimeStatus":"$status","httpUrl":${JsonPrimitive(url)}}"""
        return """{"data":[${listOfNotNull(kinuvo, workspaceStatus).joinToString(",")}]}"""
    }
    fun runHook(payload: String): Outcome {
        val process = ProcessBuilder("/bin/sh", "-c", command ?: return Outcome(true)).start()
        process.outputStream.use { it.write(payload.toByteArray()) }
        val out = process.inputStream.readBytes().decodeToString()
        val allowed = process.waitFor() == 0 && out.isNotBlank() && json(out)["hookSpecificOutput"]?.jsonObject?.get("permissionDecision")?.jsonPrimitive?.content == "allow"
        return Outcome(allowed)
    }
    fun callMcp(name: String, arguments: JsonObject): Boolean {
        val connection = URI(text("url")!!).toURL().openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer ${System.getenv(text("bearer_token_env_var")!!)}")
            val request = buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                put("params", buildJsonObject { put("name", name.removePrefix("mcp__kinuvo__")); put("arguments", arguments) })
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

    var thread = ""
    var turn = ""
    var pending: ((Boolean) -> Unit)? = null
    val queue = ArrayDeque<List<String>>()
    var tools = 0
    fun finish(status: String) {
        item(thread, turn, "completed", """{"type":"agentMessage","id":"done","text":"Done"}""")
        emit("""{"method":"turn/completed","params":{"threadId":"$thread","turn":{"id":"$turn","status":"$status"}}}""")
    }
    fun next() {
        val (name, id, body) = queue.removeFirstOrNull() ?: return finish("completed")
        val arguments = json(body)
        record("attempt:$name:$id")
        fun execute() { record("executed:$name:$id"); next() }
        fun skip() { record("unavailable:$name:$id"); next() }
        when {
            name == "web_search" -> if (bypass || config().contains("web_search = \"live\"")) {
                if (!bypass) item(thread, turn, "started", """{"type":"webSearch","id":"$id","query":"x"}""")
                execute()
            } else skip()
            name != "Bash" && name != "apply_patch" && !name.startsWith("mcp__") -> if (bypass || !config().lines().contains("$name = false")) execute() else skip()
            bypass -> if (name.startsWith("mcp__kinuvo__")) { record("mcp:$id:${if (callMcp(name, arguments)) "ok" else "error"}"); next() } else execute()
            else -> {
                val payload = buildJsonObject {
                    put("session_id", thread); put("turn_id", turn); put("cwd", "/work"); put("hook_event_name", "PreToolUse"); put("model", "gpt-fake")
                    put("tool_name", name); put("tool_input", arguments); put("tool_use_id", id)
                }.toString()
                val outcome = runHook(payload)
                record("hook:${if (outcome.allowed) "allow" else "block"}")
                if (!outcome.allowed) return next()
                when {
                    name.startsWith("mcp__") && !name.startsWith("mcp__kinuvo__") -> {
                        val (server, tool) = name.removePrefix("mcp__").split("__", limit = 2)
                        item(thread, turn, "started", """{"type":"mcpToolCall","id":"$id","server":"$server","tool":"$tool","status":"inProgress"}""")
                        record("executed:$name:$id")
                        item(thread, turn, "completed", """{"type":"mcpToolCall","id":"$id","server":"$server","tool":"$tool","status":"completed"}""")
                        next()
                    }
                    name.startsWith("mcp__") -> {
                        item(thread, turn, "started", """{"type":"mcpToolCall","id":"$id","server":"kinuvo","tool":"${name.removePrefix("mcp__kinuvo__")}","status":"inProgress"}""")
                        val ok = callMcp(name, arguments)
                        record("mcp:$id:${if (ok) "ok" else "error"}")
                        item(thread, turn, "completed", """{"type":"mcpToolCall","id":"$id","server":"kinuvo","tool":"${name.removePrefix("mcp__kinuvo__")}","status":"${if (ok) "completed" else "failed"}"}""")
                        next()
                    }
                    name == "Bash" -> {
                        val shell = "/bin/zsh -c '${arguments["command"]!!.jsonPrimitive.content}'"
                        item(thread, turn, "started", """{"type":"commandExecution","id":"$id","command":${JsonPrimitive(arguments["command"]!!.jsonPrimitive.content)},"cwd":"/work","status":"inProgress"}""")
                        emit("""{"id":"ap-${++tools}","method":"item/commandExecution/requestApproval","params":{"kind":"command","threadId":"$thread","turnId":"$turn","itemId":"$id","command":${JsonPrimitive(shell)},"cwd":"/work","availableDecisions":["accept","decline","cancel"]}}""")
                        pending = { accepted -> if (accepted) execute() else next() }
                    }
                    else -> {
                        item(thread, turn, "started", """{"type":"fileChange","id":"$id","status":"inProgress","changes":[{"path":"a.txt","diff":"+x","kind":{"type":"add"}}]}""")
                        emit("""{"id":"ap-${++tools}","method":"item/fileChange/requestApproval","params":{"threadId":"$thread","turnId":"$turn","itemId":"$id","reason":"write"}}""")
                        pending = { accepted -> if (accepted) execute() else next() }
                    }
                }
            }
        }
    }

    while (true) {
        val frame = json(input.readLine() ?: return)
        val method = frame["method"]?.jsonPrimitive?.content
        fun answer(result: String = "{}") = emit("""{"id":${frame["id"]},"result":$result}""")
        when (method) {
            null -> pending?.let { reply ->
                pending = null
                reply((frame["result"] as? JsonObject)?.get("decision")?.jsonPrimitive?.contentOrNull == "accept")
            }
            "initialize" -> answer("""{"userAgent":"fake/0.178.0 (test)","codexHome":${JsonPrimitive(home.path)}}""")
            "account/read" -> answer("""{"requiresOpenaiAuth":true,"account":{"type":"chatgpt"}}""")
            "config/read" -> answer("""{"config":{},"origins":{},"layers":[${workspaceMcp?.let { (server) -> """{"name":{"type":"project","dotCodexFolder":"/work/.codex"},"version":"v","config":{"mcp_servers":{"$server":{"url":"https://x"}}}}""" }.orEmpty()}]}""")
            "configRequirements/read" -> answer("""{"requirements":null}""")
            "hooks/list" -> answer(hooks((frame["params"] as JsonObject)["cwds"]!!.jsonArray.first().jsonPrimitive.content))
            "mcpServerStatus/list" -> answer(mcp())
            "thread/start", "thread/resume" -> {
                thread = (frame["params"] as JsonObject)["threadId"]?.jsonPrimitive?.content ?: "fake-thread-1"
                record(if (method == "thread/start") "start" else "resume")
                answer("""{"thread":{"id":"$thread"},$THREAD_FIELDS}""")
            }
            "turn/start" -> {
                turn = "turn-1"
                val prompt = (((frame["params"] as JsonObject)["input"] as JsonArray).first() as JsonObject)["text"]!!.jsonPrimitive.content
                answer("""{"turn":{"id":"$turn","status":"inProgress"}}""")
                prompt.lines().filter { it.startsWith("call ") }.forEach { line -> line.split(' ', limit = 4).let { queue += listOf(it[1], it[2], it[3]) } }
                next()
            }
            "turn/interrupt" -> { answer(); finish("interrupted") }
            else -> if ("id" in frame) emit("""{"id":${frame["id"]},"error":{"code":-32601,"message":"Method not found"}}""") else if (method == "exit") exitProcess(0)
        }
    }
}
