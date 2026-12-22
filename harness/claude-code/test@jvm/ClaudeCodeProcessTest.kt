// Real child processes: their pipes block threads and their exits take real time.
@file:RealTime

package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.testing.RealTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val DEADLINE_MILLIS = 60_000L

private val fakeCli = ClaudeCodeLauncher { _, cwd, environment ->
    val java = File(System.getProperty("java.home"), "bin/java").path
    val script = environment.getValue("FAKE_CLAUDE_SCRIPT")
    processLauncher(Dispatchers.IO).start(listOf(java, "-cp", System.getProperty("java.class.path"), "kinuvo.harness.claudecode.FakeClaudeCliKt", script), cwd, environment)
}

private class HookHandler : ClaudeCodeRequestHandler {
    override suspend fun hookCallback(request: IncomingRequest.HookCallback) =
        json("""{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"deny","permissionDecisionReason":"policy"}}""")
    override suspend fun canUseTool(request: IncomingRequest.CanUseTool) = JsonObject(emptyMap())
    override suspend fun mcpMessage(request: IncomingRequest.McpMessage) = JsonObject(emptyMap())
}

private suspend fun withFakeCli(script: String, maxLineBytes: Int = DEFAULT_MAX_LINE_BYTES, block: suspend (ClaudeCodeProcess, ClaudeCodeConnection) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val process = ClaudeCodeProcess.start(
        ClaudeCodeLaunchOptions().argv(), scope, Dispatchers.IO,
        environment = mapOf("FAKE_CLAUDE_SCRIPT" to script), launcher = fakeCli, maxLineBytes = maxLineBytes,
    )
    val connection = ClaudeCodeConnection(process, HookHandler(), scope)
    try {
        withTimeout(DEADLINE_MILLIS) { block(process, connection) }
    } finally {
        connection.close()
        scope.cancel()
    }
}

private val hooks = mapOf("PreToolUse" to listOf(HookMatcher(".*", listOf("kinuvo-policy"), 30, HookFailure.Block)))

val ClaudeCodeProcessTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a turn runs over a real process: handshake, hook round trip, result") {
        withFakeCli("turn") { process, connection ->
            assertEquals("2.1.341", connection.initialize(hooks, listOf("kinuvo")).claudeCodeVersion)
            connection.sendUserInput("Hello", "s1")
            val messages = connection.messages.toList()
            val echo = assertIs<OutputMessage.Other>(messages.first { it is OutputMessage.Other && it.subtype == "echo" })
            val reply = echo.raw["frame"]!!.jsonObject["response"]!!.jsonObject
            assertEquals(JsonPrimitive("cli-1"), reply["request_id"])
            assertEquals(
                json("""{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"deny","permissionDecisionReason":"policy"}}"""),
                reply["response"],
            )
            assertEquals(
                listOf(OutputMessage.SystemInit::class, OutputMessage.Other::class, OutputMessage.Assistant::class, OutputMessage.Result::class),
                messages.map { it::class },
            )
            assertEquals("done", assertIs<OutputMessage.Result>(messages.last()).result)
            assertEquals(ClaudeCodeLost.Reason.Eof, connection.lost.await().reason)
        }
    }

    test("initialize fails closed over a real process when hooks are not confirmed") {
        withFakeCli("no-hooks") { _, connection ->
            assertFailsWith<ClaudeCodeInitializeRefused> { connection.initialize(hooks) }
        }
    }

    test("the process dying mid-request fails it and signals lost once, with the stderr tail") {
        withFakeCli("die-on-request") { _, connection ->
            connection.initialize(hooks)
            assertFailsWith<ClaudeCodeLostException> { connection.request(ClaudeCodeRequest.SetModel("x")) }
            val lost = connection.lost.await()
            assertEquals(ClaudeCodeLost.Reason.Eof, lost.reason)
            assertTrue("fatal: boom" in lost.stderrTail)
        }
    }

    test("a malformed line is a protocol failure and kills the process") {
        withFakeCli("malformed") { process, connection ->
            connection.initialize(hooks)
            assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, connection.lost.await().reason)
            process.awaitExit()
        }
    }

    test("a line over the limit is a protocol failure and kills the process") {
        withFakeCli("oversized", maxLineBytes = 1024) { process, connection ->
            connection.initialize(hooks)
            val lost = connection.lost.await()
            assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, lost.reason)
            assertTrue("1024" in lost.detail)
            process.awaitExit()
        }
    }

    test("close kills the process tree") {
        withFakeCli("child") { process, connection ->
            connection.initialize(hooks)
            val announcement = assertIs<OutputMessage.Other>(connection.messages.first())
            val handle = ProcessHandle.of((announcement.raw["pid"] as JsonPrimitive).content.toLong()).get()
            assertTrue(handle.isAlive)
            connection.close()
            withContext(Dispatchers.IO) { handle.onExit().get(10, TimeUnit.SECONDS) }
            assertTrue(!handle.isAlive)
        }
    }

    test("a process whose start was overtaken by cancellation is killed, not dropped") {
        val pidFile = File.createTempFile("kinuvo-leak", ".pid").apply { delete() }
        lateinit var job: Job
        val cancelling = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>> get() { job.cancel(); return emptySet() }
        }
        job = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.LAZY) {
            processLauncher(Dispatchers.IO).start(listOf("sh", "-c", "echo $$ > '$pidFile'; sleep 600; :"), null, cancelling)
        }
        job.start()
        withTimeout(DEADLINE_MILLIS) { job.join() }
        assertTrue(job.isCancelled)
        // A killed shell may never write its pid; a leaked one does within moments.
        val pid = withTimeoutOrNull(2_000) {
            var written = pidFile.takeIf { it.exists() }?.readText()?.trim().orEmpty()
            while (written.isEmpty()) { delay(10); written = pidFile.takeIf { it.exists() }?.readText()?.trim().orEmpty() }
            written.toLong()
        }
        val survivor = pid?.let { ProcessHandle.of(it).orElse(null) }
        try {
            if (survivor != null) withTimeout(DEADLINE_MILLIS) { while (survivor.isAlive) delay(10) }
        } finally {
            survivor?.destroyForcibly()
            pidFile.delete()
        }
    }
}
