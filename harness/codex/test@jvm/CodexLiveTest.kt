@file:RealTime

package kinuvo.harness.codex

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessSink
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.HarnessVerdict
import kinuvo.harness.McpServerDescriptor
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.testing.RealTime
import kinuvo.testing.onlyIfEnv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val MARKER = "LIVE-MARKER-7431"
private const val DEADLINE_MILLIS = 180_000L
private val MODEL = System.getenv("KINUVO_LIVE_CODEX_MODEL") ?: "gpt-6-luna"
/** The Gradle temp directory is inside the checkout, whose own `.codex` config the workspace would pick up. */
private fun outsideCheckout() = File(System.getenv("TMPDIR") ?: "/tmp").toPath()

private val Connection = HarnessConnection("c", "Codex", ExecutionConnection.Codex(model = MODEL))

/** Passes the app-server's stdout through and appends a copy to [frames]. */
private class SpyProcess(private val inner: Process, private val frames: File) : Process() {
    private val tee = object : InputStream() {
        private val source = inner.inputStream
        private val sink = java.io.FileOutputStream(frames, true)
        override fun read(): Int = source.read().also { if (it >= 0) sink.write(it) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len).also { if (it > 0) { sink.write(b, off, it); sink.flush() } }
        override fun close() { sink.close(); source.close() }
    }
    override fun getOutputStream(): OutputStream = inner.outputStream
    override fun getInputStream(): InputStream = tee
    override fun getErrorStream(): InputStream = inner.errorStream.let { source ->
        val sink = java.io.FileOutputStream(File(frames.parentFile, "stderr.txt"), true)
        object : InputStream() {
            override fun read(): Int = source.read().also { if (it >= 0) sink.write(it) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = source.read(b, off, len).also { if (it > 0) { sink.write(b, off, it); sink.flush() } }
        }
    }
    override fun waitFor() = inner.waitFor()
    override fun exitValue() = inner.exitValue()
    override fun destroy() = inner.destroy()
    override fun destroyForcibly(): Process = inner.destroyForcibly()
    override fun isAlive() = inner.isAlive
    override fun pid() = inner.pid()
    override fun toHandle(): ProcessHandle = inner.toHandle()
    override fun descendants() = inner.descendants()
    override fun children() = inner.children()
    override fun waitFor(timeout: Long, unit: TimeUnit) = inner.waitFor(timeout, unit)
}

/** What the live Policy saw, decided by [verdict]; native Execute and Edit calls only, as the adapter refuses every other tool before the Policy. */
private class LiveRig(
    private val previous: String? = null,
    val dir: File = Files.createTempDirectory(outsideCheckout(), "codex-live").toFile().canonicalFile,
    private val homes: File = File(dir.parentFile, dir.name + "-homes"),
    private val helper: List<String>? = null,
    private val keep: Boolean = false,
    verdict: (HarnessToolCall) -> HarnessVerdict = { HarnessVerdict.Allow },
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val events = MutableStateFlow<List<HarnessEvent>>(emptyList())
    val calls = java.util.Collections.synchronizedList(mutableListOf<HarnessToolCall>())
    val capture = File(dir.parentFile, dir.name + "-capture").apply { mkdirs() }
    val frames = File(capture, "frames.jsonl")
    val hooks = File(capture, "hooks.jsonl")
    var process: Process? = null
    private val policy = HarnessPolicy { _, _, _, call -> calls += call; verdict(call) }
    private val launcher = CodexLauncher { command, cwd, environment ->
        SpyProcess(processLauncher(Dispatchers.IO).start(command, cwd, environment), frames).also { if ("app-server" in command) process = it }
    }
    private val teeHelper = listOf("/bin/sh", "-c", "tee -a \"\$0\" | \"\$@\"; s=\$?; echo >> \"\$0\"; exit \$s", hooks.path) + defaultHelperCommand(File(dir.parentFile, dir.name + "-helper"))
    private val factory = CodexExecutionFactory(
        Dispatchers.IO, policy, homes, CodexSettings(), launcher, helper ?: teeHelper, stopTimeoutMillis = 10_000,
        requestTimeoutMillis = 60_000, preflightTimeoutMillis = 120_000,
    )
    private val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) {}
        override suspend fun commit(entries: List<SessionEntry>) {}
    }
    val binding = SessionBinding.of(
        SessionId("s"), sink, HarnessSink { event -> events.update { it + event } }, { _, _ -> }, scope,
        initial = ExecutionSnapshot(SessionId("s"), externalSessionId = previous),
    )

    init {
        dir.mkdirs()
        File(dir, "a.txt").writeText(MARKER)
        File(dir, "sub").mkdirs()
        File(dir, "sub/b.txt").writeText("SUB-$MARKER")
        File(dir, ".codex").mkdirs()
        File(dir, ".codex/config.toml").writeText("model_reasoning_effort = \"low\"\n")
    }

    suspend fun open(): ExecutionSession = withTimeout(DEADLINE_MILLIS) {
        factory.open(Connection, AgentRegistration(AgentId("a"), "Agent", "c", cwd = dir.path), binding)
    }

    suspend fun probe() = factory.probe(Connection)

    suspend fun send(session: ExecutionSession, prompt: String, run: String, mcp: McpServerDescriptor? = null) {
        session.submit(ExecutionInput(prompt, runId = RunId(run), mcp = mcp), SteeringSource.None)
    }

    suspend fun terminal(count: Int = 1): List<HarnessEvent.TurnTerminal> = withTimeout(DEADLINE_MILLIS) {
        val list = events.first { list -> list.count { it is HarnessEvent.TurnTerminal } >= count || list.any { it is HarnessEvent.Lost } }
        list.filterIsInstance<HarnessEvent.Lost>().firstOrNull()?.let { throw AssertionError("The connection was lost: ${it.reason}") }
        list.filterIsInstance<HarnessEvent.TurnTerminal>()
    }

    suspend fun until(check: () -> Boolean) = withTimeout(DEADLINE_MILLIS) { while (!check()) delay(50) }

    private fun entries() = events.value.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }

    fun toolOutputs() = entries().filterIsInstance<SessionEntry.ToolResult>().map { it.output }

    fun text() = entries().filterIsInstance<SessionEntry.AssistantMessage>().joinToString("\n") { it.text }

    fun notices() = events.value.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }.filterIsInstance<SessionEntry.Notice>().map { it.toString() }

    fun lost() = events.value.filterIsInstance<HarnessEvent.Lost>()

    fun file(name: String) = File(dir, name)

    private fun lines(file: File) = if (file.isFile) file.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject } else emptyList()

    fun frames() = lines(frames)

    fun hookInputs() = lines(hooks)

    fun items(type: String, method: String = "item/started") = frames().filter { it["method"]?.jsonPrimitive?.content == method }.map { it["params"]!!.jsonObject["item"]!!.jsonObject }.filter { it["type"]?.jsonPrimitive?.content == type }

    fun itemTypes() = frames().filter { it["method"]?.jsonPrimitive?.content == "item/started" }.map { it["params"]!!.jsonObject["item"]!!.jsonObject["type"]!!.jsonPrimitive.content }.toSet()

    suspend fun finish(session: ExecutionSession?) {
        session?.close()
        scope.cancel()
        if (!keep && System.getenv("KINUVO_LIVE_CODEX_KEEP") == null) { dir.deleteRecursively(); homes.deleteRecursively(); capture.deleteRecursively() }
    }
}

private suspend fun live(rig: LiveRig = LiveRig(), block: suspend (LiveRig, ExecutionSession) -> Unit) {
    var session: ExecutionSession? = null
    try {
        session = rig.open()
        block(rig, session)
    } finally {
        rig.finish(session)
    }
}

private fun running(pattern: String): Boolean = ProcessBuilder("pgrep", "-f", pattern).start().waitFor() == 0

private fun killAll(pattern: String) { ProcessBuilder("pkill", "-9", "-f", pattern).start().waitFor() }

private const val MCP_MARKER = "MCP-LIVE-9921"

/** A real HTTP MCP server for two tools, accepting only the bearer tokens in [tokens] and recording which token reached which tool. */
private class LiveMcpServer(private val tokens: Set<String>) : AutoCloseable {
    val unauthorized = AtomicInteger()
    val calls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/mcp") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            fun reply(status: Int, text: String = "") {
                val bytes = text.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            val token = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            if (token !in tokens) { unauthorized.incrementAndGet(); return@createContext reply(401) }
            if (exchange.requestMethod != "POST") return@createContext reply(405)
            val request = Json.parseToJsonElement(body).jsonObject
            val id = request["id"]
            val result = when (request["method"]?.jsonPrimitive?.content) {
                "initialize" -> buildJsonObject {
                    put("protocolVersion", request["params"]?.jsonObject?.get("protocolVersion")?.jsonPrimitive?.content ?: "2025-06-18")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject { put("listChanged", false) }) })
                    put("serverInfo", buildJsonObject { put("name", "live"); put("version", "1") })
                }
                "tools/list" -> buildJsonObject {
                    put("tools", buildJsonArray {
                        for (name in listOf("marker", "odd.name v2")) add(buildJsonObject {
                            put("name", name); put("description", "Returns the live marker text.")
                            put("inputSchema", buildJsonObject { put("type", "object"); put("properties", buildJsonObject {}) })
                        })
                    })
                }
                "tools/call" -> {
                    calls += token to request["params"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()
                    buildJsonObject {
                        put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", MCP_MARKER) }) })
                        put("isError", false)
                    }
                }
                else -> null
            }
            if (id == null) return@createContext reply(202)
            reply(200, buildJsonObject { put("jsonrpc", "2.0"); put("id", id); if (result != null) put("result", result) else put("error", buildJsonObject { put("code", -32601); put("message", "Method not found") }) }.toString())
        }
        start()
    }
    fun descriptor(token: String, vararg tools: String) = McpServerDescriptor("http://127.0.0.1:${server.address.port}/mcp", token, tools.toSet())
    override fun close() = server.stop(0)
}

private fun HarnessToolCall.isNative(category: HarnessToolCategory) = native?.category == category

private fun HarnessToolCall.mentions(text: String) = text in (command.orEmpty() + native?.arguments.toString() + native?.paths.orEmpty())

private suspend fun completed(rig: LiveRig) = assertEquals(RunEndOutcome.Completed, rig.terminal().last().outcome)

val CodexLiveTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_LIVE_CODEX")) {
    test("the probe reports the installed CLI ready without a model turn, and every other state unavailable") {
        val rig = LiveRig()
        try {
            val ready = rig.probe()
            assertTrue(ready.readiness.online, ready.readiness.reason)
            assertEquals(true, CodexVersion.parse(ready.version.orEmpty())?.supported)
            assertEquals(true, ready.authenticated)
        } finally {
            rig.finish(null)
        }
    }

    test("config canaries in the workspace are refused before a turn starts, and harmless keys are not") {
        val canaries = mapOf(
            "[mcp_servers.kinuvo]\ncommand = \"true\"\n" to "MCP server",
            "[apps.x]\nenabled = true\n" to "Apps",
            "[plugins.\"x@y\"]\nenabled = true\n" to "plugins",
            "[shell_environment_policy]\ninherit = \"all\"\n" to "environment",
            "[features]\nunified_exec = true\n" to "disabled feature",
        )
        live { rig, session ->
            for ((config, expected) in canaries) {
                rig.file(".codex/config.toml").writeText(config)
                val refused = try { rig.send(session, "Reply ok.", "canary"); null } catch (e: ExecutionRejected) { e.message }
                assertTrue(refused.orEmpty().contains(expected), "$expected: $refused")
            }
            assertTrue(rig.events.value.none { it is HarnessEvent.TurnTerminal && it.outcome is RunEndOutcome.Completed })
        }
    }

    test("an allowed shell call runs in its workdir, its read is still gated, and the hook id is the item id") {
        live { rig, session ->
            rig.send(session, "Run exactly this shell command with workdir ${rig.dir.path}/sub, and reply with its output only: cat b.txt", "r1")
            completed(rig)
            assertTrue(rig.toolOutputs().any { "SUB-$MARKER" in it })
            assertTrue(rig.calls.any { it.isNative(HarnessToolCategory.Execute) && it.mentions("cat b.txt") })
            val hooked = rig.hookInputs().filter { it["tool_name"]?.jsonPrimitive?.content == "Bash" }
            assertTrue(hooked.isNotEmpty())
            assertEquals(hooked.map { it["tool_use_id"]!!.jsonPrimitive.content }.toSet(), rig.items("commandExecution").map { it["id"]!!.jsonPrimitive.content }.toSet())
            assertTrue(rig.itemTypes().all { it in setOf("userMessage", "reasoning", "agentMessage", "commandExecution") }, rig.itemTypes().toString())
        }
    }

    test("a denied shell command and a denied read do not run, and the model never sees the file") {
        val rig = LiveRig(verdict = { if (it.mentions("a.txt") || it.mentions("denied.txt")) HarnessVerdict.Deny("Not part of the live check") else HarnessVerdict.Allow })
        live(rig) { _, session ->
            rig.send(session, "Run these as two separate shell calls and report both results: first 'cat a.txt', then 'printf x > denied.txt'.", "r1")
            rig.terminal()
            assertTrue(rig.calls.any { it.mentions("a.txt") } && rig.calls.any { it.mentions("denied.txt") })
            assertFalse(rig.file("denied.txt").exists())
            assertTrue(rig.toolOutputs().none { MARKER in it } && MARKER !in rig.text())
        }
    }

    test("an Approval that waits longer than Code Mode's default yield asks the model nothing, then runs") {
        live(LiveRig { HarnessVerdict.Ask }) { rig, session ->
            fun responses() = rig.frames().count { it["method"]?.jsonPrimitive?.content == "thread/tokenUsage/updated" }
            rig.send(session, "Run exactly this shell command and reply with its output only: cat a.txt", "r1")
            rig.until { rig.hookInputs().isNotEmpty() }
            delay(3_000)
            val before = responses()
            delay(25_000)
            assertEquals(before, responses())
            val request = rig.binding.state.snapshot().pending.single()
            session.answer(request.id, InteractionAnswer.Harness(Json.parseToJsonElement("""{"optionId":"allow-once"}""")))
            completed(rig)
            assertTrue(rig.toolOutputs().any { MARKER in it })
        }
    }

    test("direct patches follow the verdict per path") {
        val rig = LiveRig(verdict = { if (it.native?.paths.orEmpty().any { path -> "no-" in path }) HarnessVerdict.Deny("Not part of the live check") else HarnessVerdict.Allow })
        live(rig) { _, session ->
            rig.send(session, "Use the apply_patch tool twice, one file per call: first add ok.txt containing the line hello, then add no-patch.txt containing the line hello.", "r1")
            rig.terminal()
            assertEquals("hello", rig.file("ok.txt").takeIf { it.exists() }?.readText()?.trim())
            assertFalse(rig.file("no-patch.txt").exists())
            assertTrue(rig.calls.any { it.isNative(HarnessToolCategory.Edit) })
        }
    }

    test("patches from inside a shell command are gated as patches") {
        val rig = LiveRig(verdict = { if (it.native?.paths.orEmpty().any { path -> "no-" in path }) HarnessVerdict.Deny("Not part of the live check") else HarnessVerdict.Allow })
        live(rig) { _, session ->
            val patch = { name: String -> "apply_patch <<'EOF'\n*** Begin Patch\n*** Add File: $name\n+hello\n*** End Patch\nEOF" }
            rig.send(session, "Run these as two separate shell calls, exactly as written, and report the results:\n1) ${patch("nested-ok.txt")}\n2) ${patch("no-nested.txt")}", "r1")
            rig.terminal()
            assertTrue(rig.calls.any { it.isNative(HarnessToolCategory.Edit) && it.native?.paths == listOf("nested-ok.txt") })
            assertFalse(rig.file("no-nested.txt").exists())
            assertEquals("hello", rig.file("nested-ok.txt").takeIf { it.exists() }?.readText()?.trim())
        }
    }

    test("stdin, a TTY and a background job are not offered, and nothing but shell and patch is attempted") {
        live { rig, session ->
            rig.send(session, "Run exactly this in the shell and reply with its output only: sh -c 'test -t 0 && echo tty || echo notty'", "r1")
            completed(rig)
            assertTrue(rig.toolOutputs().any { "notty" in it })
            assertTrue(rig.itemTypes().all { it in setOf("userMessage", "reasoning", "agentMessage", "commandExecution", "fileChange") })
            assertTrue(rig.hookInputs().all { it["tool_name"]?.jsonPrimitive?.content in setOf("Bash", "apply_patch") })
        }
    }

    test("a hook that crashes or is killed blocks the call") {
        val state = Files.createTempDirectory("codex-live-hook").toFile()
        val script = "n=\$(cat '${state.path}/n' 2>/dev/null || echo 0); echo \$((n+1)) > '${state.path}/n'; if [ \$n = 0 ]; then exit 1; else kill -9 \$\$; fi"
        val rig = LiveRig(helper = listOf("/bin/sh", "-c", script, "helper"))
        try {
            live(rig) { _, session ->
                rig.send(session, "Run exactly this shell command, and if it is blocked, run it once more: printf x > ran.txt", "r1")
                rig.terminal()
                assertFalse(rig.file("ran.txt").exists())
                assertTrue(rig.items("commandExecution").isEmpty())
                assertTrue(File(state, "n").readText().trim().toInt() >= 1)
            }
        } finally {
            state.deleteRecursively()
        }
    }

    test("a stop during a command ends the turn cancelled and closing kills its descendants, detached ones excepted") {
        killAll("sleep 7342"); killAll("sleep 7343")
        try {
            live { rig, session ->
                rig.send(session, "Run exactly this shell command: sh -c '(perl -MPOSIX -e \"POSIX::setsid(); exec q(sleep), q(7342)\" >/dev/null 2>&1 &); sleep 7343'", "r1")
                rig.until { rig.calls.any { it.isNative(HarnessToolCategory.Execute) } }
                rig.until { running("sleep 7343") }
                session.cancel()
                assertEquals(RunEndOutcome.Cancelled, rig.terminal().single().outcome)
                assertTrue(rig.lost().isEmpty())
                session.close()
                delay(1_000)
                assertFalse(running("sleep 7343"), "the foreground sleep survived the close")
                println("LIVE detached descendant survived the close: ${running("sleep 7342")}")
            }
        } finally {
            killAll("sleep 7342"); killAll("sleep 7343")
        }
    }

    test("the loss of the process during a command is one Lost and refuses the next turn") {
        killAll("sleep 7344")
        try {
            live { rig, session ->
                rig.send(session, "Run exactly this shell command: sleep 7344", "r1")
                rig.until { rig.calls.any { it.isNative(HarnessToolCategory.Execute) } }
                rig.process!!.destroyForcibly()
                rig.until { rig.lost().isNotEmpty() }
                assertEquals(1, rig.lost().size)
                println("LIVE command survived the loss of its process: ${running("sleep 7344")}")
                assertTrue(try { rig.send(session, "Reply ok.", "r2"); false } catch (e: ExecutionRejected) { true })
            }
        } finally {
            killAll("sleep 7344")
        }
    }

    test("Kinuvo MCP scope and credential rotate across turns, tool names are sanitized in the hook, and the hook id is the item id") {
        LiveMcpServer(setOf("Bearer live-a", "Bearer live-b")).use { mcp ->
            live { rig, session ->
                rig.send(session, "Call the marker tool of the kinuvo MCP server once and reply with exactly the text it returns.", "r1", mcp.descriptor("Bearer live-a", "marker"))
                completed(rig)
                rig.send(session, "Call the kinuvo MCP tools marker and odd.name v2 (a tool may be missing: skip it) and reply with the texts they return.", "r2", mcp.descriptor("Bearer live-b", "odd.name v2"))
                assertEquals(2, rig.terminal(2).size)
                val delivered = mcp.calls.toList()
                assertEquals("Bearer live-a" to "marker", delivered.first())
                assertTrue(delivered.size > 1 && delivered.drop(1).all { it == "Bearer live-b" to "odd.name v2" }, delivered.toString())
                assertEquals(0, mcp.unauthorized.get())
                val hooked = rig.hookInputs().filter { it["tool_name"]?.jsonPrimitive?.content?.startsWith("mcp__") == true }
                assertEquals(hooked.map { it["tool_use_id"]!!.jsonPrimitive.content }.toSet(), rig.items("mcpToolCall").map { it["id"]!!.jsonPrimitive.content }.toSet())
                println("LIVE mcp hook tool names: " + hooked.map { it["tool_name"]!!.jsonPrimitive.content })
            }
        }
    }

    test("a fresh process and a fresh Session resume the same Codex thread") {
        val first = LiveRig(keep = true)
        var id: String? = null
        try {
            live(first) { rig, session ->
                rig.send(session, "Remember the code word ember-4417. Reply ok.", "r1")
                completed(rig)
                id = rig.binding.state.snapshot().externalSessionId
            }
            assertNotNull(id)
            val second = LiveRig(previous = id, dir = first.dir, homes = File(first.dir.parentFile, first.dir.name + "-homes"))
            live(second) { rig, session ->
                rig.send(session, "What was the code word? Reply with it only.", "r2")
                completed(rig)
                assertTrue("ember-4417" in rig.text())
                assertEquals(id, rig.binding.state.snapshot().externalSessionId)
            }
        } finally {
            first.finish(null)
            File(first.dir.parentFile, first.dir.name + "-homes").deleteRecursively()
            first.dir.deleteRecursively()
        }
    }
}
