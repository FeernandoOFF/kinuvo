@file:RealTime

package kinuvo.harness.codex

import kinuvo.testing.RealTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread as startThread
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

private fun webJournal(line: String) {
    System.getenv("FAKE_JOURNAL")?.let { File("$it.web").appendText(line + "\n") }
}

private fun journalLines(): List<String> = System.getenv("FAKE_JOURNAL")?.let(::File)?.takeIf { it.exists() }?.readLines().orEmpty()

private const val THREAD_FIELDS = """"model":"gpt-fake","modelProvider":"openai","approvalPolicy":"untrusted","approvalsReviewer":"user","sandbox":{"type":"dangerFullAccess"},"instructionSources":[]"""

private fun item(thread: String, turn: String, event: String, body: String) = """{"method":"item/$event","params":{"threadId":"$thread","turnId":"$turn","item":$body}}"""

private fun turnCompleted(thread: String, turn: String, status: String, error: String? = null) =
    """{"method":"turn/completed","params":{"threadId":"$thread","turn":{"id":"$turn","status":"$status"${error?.let { ""","error":{"message":"$it"}""" }.orEmpty()}}}}"""

private class HookOutcome(val allowed: Boolean, val detail: String, val updated: String? = null)

private fun codexHome() = File(System.getenv("CODEX_HOME"))

private fun configText() = File(codexHome(), "config.toml").takeIf { it.exists() }?.readText().orEmpty()

private fun tomlString(raw: String) = Json.parseToJsonElement(raw.trim()).jsonPrimitive.content

private fun hookCommand(): String? = configText().lines().firstOrNull { it.startsWith("command = ") }?.let { tomlString(it.removePrefix("command = ")) }

private fun hookHash(command: String) = "sha256:" + command.hashCode().toUInt().toString(16)

private fun hookKey() = File(codexHome(), "config.toml").path + ":pre_tool_use:0:0"

/** The trust Codex would read from the private home: trusted when the state names this hook's current hash, modified when it names another. */
private fun trustStatus(command: String): String {
    val lines = configText().lines()
    val state = lines.indexOfFirst { it.startsWith("[hooks.state.") }
    if (state < 0) return "untrusted"
    val hash = lines.drop(state).firstOrNull { it.startsWith("trusted_hash = ") }?.let { tomlString(it.removePrefix("trusted_hash = ")) }
    return if (hash == hookHash(command)) "trusted" else "modified"
}

private fun setting(key: String) = configText().lines().firstOrNull { it.startsWith("$key = ") }?.removePrefix("$key = ")

/** The servers FAKE_MCP_EXTRA adds to the status list: a JSON array of server statuses, as for a workspace's own MCP servers. */
private fun extraServers() = (Json.parseToJsonElement(System.getenv("FAKE_MCP_EXTRA") ?: "[]") as JsonArray).map(Any::toString)

/** The configured Kinuvo MCP server as Codex lists it, or what FAKE_MCP says: a JSON array, or wrong-server, extra-tool, missing-tool, down, malformed. */
private fun mcpStatus(): String {
    val mode = System.getenv("FAKE_MCP")
    if (mode?.startsWith("[") == true) return """{"data":$mode}"""
    val extra = extraServers()
    val url = setting("url")?.let(::tomlString) ?: return """{"data":[${extra.joinToString(",")}]}"""
    if (mode == "malformed") return """{"data":"nope"}"""
    val listed = (Json.parseToJsonElement(setting("enabled_tools")!!) as JsonArray).map { it.jsonPrimitive.content }
    val tools = when (mode) { "extra-tool" -> listed + "extra"; "missing-tool" -> listed.drop(1); else -> listed }
    val kinuvo = """{"name":"${if (mode == "wrong-server") "other" else "kinuvo"}","tools":{${tools.joinToString(",") { "\"$it\":{}" }}},"authStatus":"bearerToken","runtimeStatus":"${if (mode == "down") "failed" else "connected"}","httpUrl":${JsonPrimitive(url)}}"""
    return """{"data":[${(listOf(kinuvo) + extra).joinToString(",")}]}"""
}

/** Calls the configured MCP server as Codex would, with the capability from the environment variable the config names (FAKE_MCP_CAPABILITY replaces it); journals mcp:<status>. */
private fun postMcp(tool: String) {
    val connection = java.net.URI(tomlString(setting("url")!!)).toURL().openConnection() as java.net.HttpURLConnection
    try {
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("X-Codex-Header", "chosen")
        connection.setRequestProperty("Authorization", "Bearer ${System.getenv("FAKE_MCP_CAPABILITY") ?: System.getenv(tomlString(setting("bearer_token_env_var")!!))}")
        connection.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"${tool.removePrefix("mcp__kinuvo__")}","arguments":{}}}""".toByteArray()) }
        journal("mcp:${connection.responseCode}")
    } catch (e: java.io.IOException) {
        journal("mcp:unreachable")
    } finally {
        connection.disconnect()
    }
}

private fun hooksList(cwd: String): String {
    val command = hookCommand()
    val ours = command?.takeIf { System.getenv("FAKE_NO_HOOK") == null }?.let {
        """{"key":${JsonPrimitive(hookKey())},"eventName":"preToolUse","handlerType":"command","command":${JsonPrimitive(it)},"async":false,"matcher":"*","timeoutSec":${System.getenv("FAKE_HOOK_LISTED_TIMEOUT") ?: "600"},"source":"user","sourcePath":${JsonPrimitive(File(codexHome(), "config.toml").path)},"enabled":${System.getenv("FAKE_HOOK_DISABLED") == null},"isManaged":false,"currentHash":"${hookHash(it)}","trustStatus":"${trustStatus(it)}"}"""
    }
    val hooks = listOfNotNull(ours) + (System.getenv("FAKE_HOOKS_EXTRA")?.let { (Json.parseToJsonElement(it) as JsonArray).map(Any::toString) }.orEmpty())
    return """{"data":[{"cwd":${JsonPrimitive(cwd)},"hooks":[${hooks.joinToString(",")}],"warnings":[],"errors":[]}]}"""
}

/** Runs the configured hook command as Codex would: stdin payload, exit 0 with a decision, 2 to block, anything else failed, which the generated config blocks. */
private fun runHook(payload: String, onStarted: (Process) -> Unit): HookOutcome {
    val command = hookCommand() ?: return HookOutcome(true, "no hook")
    val process = ProcessBuilder("/bin/sh", "-c", command).start()
    onStarted(process)
    process.outputStream.use { it.write(payload.toByteArray()) }
    val out = StringBuilder()
    val err = StringBuilder()
    val readers = listOf(startThread { out.append(process.inputStream.readBytes().decodeToString()) }, startThread { err.append(process.errorStream.readBytes().decodeToString()) })
    val timeout = System.getenv("FAKE_HOOK_TIMEOUT_MS")?.toLong() ?: 30_000
    val expired = System.getenv("FAKE_HOOK_TIMEOUT_FILE")?.let(::File)
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
    while (!process.waitFor(20, TimeUnit.MILLISECONDS)) {
        if (expired?.exists() == true || (expired == null && System.nanoTime() >= deadline)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly().waitFor()
            readers.forEach { it.join() }
            return HookOutcome(false, "hook timed out")
        }
    }
    readers.forEach { it.join() }
    return when (process.exitValue()) {
        0 -> {
            if (out.isBlank()) return HookOutcome(true, "continue")
            val output = (Json.parseToJsonElement(out.toString()) as JsonObject)["hookSpecificOutput"]!!.jsonObject
            if (output["permissionDecision"]!!.jsonPrimitive.content == "allow") HookOutcome(true, "allow", output["updatedInput"]?.toString()) else HookOutcome(false, output["permissionDecisionReason"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
        2 -> HookOutcome(false, err.toString().trim())
        else -> HookOutcome(false, "hook failed")
    }
}

/**
 * A multi-turn `codex app-server` stand-in: initialize, account/read, thread/start or thread/resume, turn/start and turn/interrupt, journaled to
 * FAKE_JOURNAL. The prompt picks the turn: hello, command, patch, slow, stubborn, crash, silent, refuse, tool, replay, fail.
 */
private fun session(input: java.io.BufferedReader) {
    fun emit(line: String) = synchronized(System.out) {
        System.out.println(line)
        System.out.flush()
    }
    fun answer(request: JsonObject, result: String = "{}") = emit("""{"id":${request["id"]},"result":$result}""")
    var thread = ""
    var turn = ""
    var waiting: String? = null
    var interrupted = false
    var activeHook: Process? = null
    var tools = 0
    var hooks = 0
    var finishAfter: (() -> String)? = null
    var configReads = 0
    val signedIn = System.getenv("FAKE_SIGNED_OUT") == null
    val version = System.getenv("FAKE_VERSION") ?: "0.178.0"

    fun finish(status: String, error: String? = null) {
        waiting = null
        emit(turnCompleted(thread, turn, status, error))
    }

    fun toolItem(id: String, name: String, input: JsonObject, status: String): String =
        if (name == "Bash") """{"type":"commandExecution","id":"$id","command":${JsonPrimitive(input["command"]!!.jsonPrimitive.content)},"cwd":"/work","status":"$status"}"""
        else """{"type":"fileChange","id":"$id","status":"$status","changes":[{"path":"a.txt","diff":"+x","kind":{"type":"add"}}]}"""

    fun tool(name: String, input: JsonObject) {
        val id = "exec-$turn-${++tools}"
        val forged = System.getenv("FAKE_HOOK_SESSION")
        startThread {
            var outcome: HookOutcome? = null
            repeat(if (System.getenv("FAKE_HOOK_REPLAY") != null) 2 else 1) {
                val payload = buildJsonObject {
                    put("session_id", forged ?: thread); put("turn_id", turn); put("transcript_path", "/nonexistent/rollout.jsonl"); put("cwd", "/work")
                    put("hook_event_name", "PreToolUse"); put("model", "gpt-fake"); put("permission_mode", "default")
                    put("tool_name", name); put("tool_input", input); put("tool_use_id", id)
                }.toString()
                outcome = runHook(payload) { activeHook = it }
                journal("hook ${if (outcome!!.allowed) "allow" else "block"} $name ${outcome!!.detail}")
                outcome!!.updated?.let { journal("updated $it") }
            }
            activeHook = null
            if (interrupted) return@startThread
            if (outcome!!.allowed && name.startsWith("mcp__")) {
                val (server, tool) = name.removePrefix("mcp__").split("__", limit = 2).let { it[0] to it[1] }
                val body = """{"type":"mcpToolCall","id":"$id","server":"$server","tool":"$tool","arguments":{"q":1},"status":"STATUS","result":null,"error":null}"""
                emit(item(thread, turn, "started", body.replace("STATUS", "inProgress")))
                if (server == "kinuvo") postMcp(name) else journal("workspace-mcp:$server:$tool")
                emit(item(thread, turn, "completed", body.replace("STATUS", "completed")))
                return@startThread finish("completed")
            }
            if (!outcome!!.allowed) {
                emit(item(thread, turn, "started", """{"type":"agentMessage","id":"m$id","text":""}"""))
                emit(item(thread, turn, "completed", """{"type":"agentMessage","id":"m$id","text":"Blocked"}"""))
                return@startThread finish("completed")
            }
            emit(item(thread, turn, "started", toolItem(id, name, input, "inProgress")))
            if (System.getenv("FAKE_NO_APPROVAL") != null) {
                emit(item(thread, turn, "completed", toolItem(id, name, input, "completed")))
                return@startThread finish("completed")
            }
            finishAfter = { toolItem(id, name, input, "STATUS") }
            // Before asking: the answer can arrive as soon as the request is out.
            waiting = name
            val shown = System.getenv("FAKE_APPROVAL_COMMAND") ?: "/bin/zsh -c '${input["command"]!!.jsonPrimitive.content}'"
            if (name == "Bash") {
                emit("""{"id":"ap-1","method":"item/commandExecution/requestApproval","params":{"kind":"command","threadId":"$thread","turnId":"$turn","itemId":"$id","command":${JsonPrimitive(shown)},"cwd":"/work","availableDecisions":${System.getenv("FAKE_DECISIONS") ?: """["accept","decline","cancel"]"""}}}""")
            } else {
                emit("""{"id":"ap-2","method":"item/fileChange/requestApproval","params":{"threadId":"$thread","turnId":"$turn","itemId":"$id","reason":"write"}}""")
            }
        }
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
            "command" in prompt -> tool("Bash", buildJsonObject { put("command", System.getenv("FAKE_COMMAND") ?: "ls") })
            "patch" in prompt -> tool("apply_patch", buildJsonObject { put("command", System.getenv("FAKE_PATCH") ?: "*** Begin Patch\n*** Add File: a.txt\n+x\n*** End Patch") })
            "delegate" in prompt -> tool(System.getenv("FAKE_MCP_TOOL") ?: "mcp__kinuvo__probe", buildJsonObject {})
            "ghost" in prompt -> {
                waiting = "ghost"
                emit("""{"id":"ap-9","method":"item/commandExecution/requestApproval","params":{"kind":"command","threadId":"$thread","turnId":"$turn","itemId":"ghost","command":"ls","cwd":"/work"}}""")
            }
            "webtool" in prompt -> emit(item(thread, turn, "started", """{"type":"webSearch","id":"w1","query":"x"}""")).also { finish("completed") }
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
            val pending = waiting
            if (pending != null && pending != "slow" && pending != "stubborn") {
                journal("decision:$decision")
                waiting = null
                if (pending != "ghost") {
                    val status = if (decision == "accept") "completed" else "declined"
                    emit(item(thread, turn, "completed", finishAfter!!().replace("STATUS", status)))
                    emit(item(thread, turn, "completed", """{"type":"agentMessage","id":"m2","text":"Done"}"""))
                }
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
            "model/list" -> if (System.getenv("FAKE_NO_MODELS") == null) answer(frame, """{"data":[{"model":"gpt-a","displayName":"GPT-A","description":"Best","isDefault":true},{"model":"gpt-b"},{"model":"gpt-c","hidden":true}]}""")
                else emit("""{"id":${frame["id"]},"error":{"code":-32601,"message":"Unknown method"}}""")
            "thread/start" -> {
                webJournal("${(((frame["params"] as JsonObject)["config"] as? JsonObject)?.get("web_search"))?.jsonPrimitive?.content}")
                thread = "thread-${journalLines().count { it == "start" } + 1}"
                journal("start")
                answer(frame, """{"thread":{"id":"$thread"},$THREAD_FIELDS}""")
            }
            "thread/resume" -> {
                thread = (frame["params"] as JsonObject)["threadId"].toString().trim('"')
                journal("resume $thread")
                webJournal("${(((frame["params"] as JsonObject)["config"] as? JsonObject)?.get("web_search"))?.jsonPrimitive?.content}")
                if (System.getenv("FAKE_HANG") == "resume") {
                    System.getenv("FAKE_SIGNAL_PORT")?.let { port -> java.net.Socket("127.0.0.1", port.toInt()).use { it.getOutputStream().write("resume".toByteArray()) } }
                    continue
                }
                if (!journalLines().contains("start") ) emit("""{"id":${frame["id"]},"error":{"code":-32000,"message":"no rollout found"}}""") else answer(frame, """{"thread":{"id":"$thread"},$THREAD_FIELDS}""")
            }
            "turn/start" -> {
                turn = "turn-${journalLines().count { it.startsWith("prompt ") } + 1}"
                interrupted = false
                val prompt = ((frame["params"] as JsonObject)["input"] as JsonArray).first().let { (it as JsonObject)["text"].toString().trim('"') }
                journal("prompt $prompt")
                script(prompt, frame)
            }
            "turn/interrupt" -> {
                journal("interrupt")
                interrupted = true
                answer(frame)
                activeHook?.destroyForcibly()
                if (waiting == "slow" || activeHook != null) {
                    finish("interrupted")
                }
            }
            "config/read" -> {
                if (System.getenv("FAKE_HANG") == "config") continue
                val trusted = configText().lines().any { it.startsWith("[projects.") } && configText().contains("trust_level = \"trusted\"")
                val later = System.getenv("FAKE_WORKSPACE_CONFIG_LATER")?.takeIf { configReads++ > 0 }
                val workspace = (later ?: System.getenv("FAKE_WORKSPACE_CONFIG"))?.takeIf { trusted }?.let { """{"name":{"type":"project","dotCodexFolder":"/work/.codex"},"config":$it}""" }
                val user = System.getenv("FAKE_CONFIG")?.let { """{"name":{"type":"user","file":"${codexHome()}/config.toml"},"version":"v","config":$it}""" }
                val layers = (Json.parseToJsonElement(System.getenv("FAKE_LAYERS") ?: "[]") as JsonArray).map(Any::toString) + listOfNotNull(user, workspace)
                answer(frame, """{"config":${System.getenv("FAKE_CONFIG") ?: "{}"},"origins":{},"layers":[${layers.joinToString(",")}]}""")
            }
            "configRequirements/read" -> answer(frame, """{"requirements":${System.getenv("FAKE_REQUIREMENTS") ?: "null"}}""")
            "hooks/list" -> answer(frame, hooksList(((frame["params"] as JsonObject)["cwds"] as JsonArray).first().jsonPrimitive.content))
            "mcpServerStatus/list" -> answer(frame, mcpStatus())
            else -> emit("""{"id":${frame["id"]},"error":{"code":-32601,"message":"Method not found"}}""")
        }
    }
}
