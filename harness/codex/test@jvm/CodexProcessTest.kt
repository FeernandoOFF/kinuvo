// Real child processes: their pipes block threads and their exits take real time.
@file:RealTime

package kinuvo.harness.codex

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private const val DEADLINE_MILLIS = 60_000L

private val fakeServer = CodexLauncher { _, cwd, environment ->
    val java = File(System.getProperty("java.home"), "bin/java").path
    val script = environment.getValue("FAKE_CODEX_SCRIPT")
    processLauncher(Dispatchers.IO).start(listOf(java, "-cp", System.getProperty("java.class.path"), "kinuvo.harness.codex.FakeCodexAppServerKt", script), cwd, environment)
}

private class Approvals : CodexRequestHandler {
    override suspend fun commandApproval(request: CommandApprovalRequest) = ApprovalDecision.Decline
    override suspend fun fileChangeApproval(request: FileChangeApprovalRequest) = ApprovalDecision.Accept
    override suspend fun mcpElicitation(request: McpElicitationRequest) = false
}

private suspend fun withFakeServer(script: String, maxLineBytes: Int = DEFAULT_MAX_LINE_BYTES, block: suspend (CodexProcess, CodexConnection) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val process = CodexProcess.start(
        CodexLaunchOptions().argv(), scope, Dispatchers.IO,
        environment = mapOf("FAKE_CODEX_SCRIPT" to script), launcher = fakeServer, maxLineBytes = maxLineBytes,
    )
    val connection = CodexConnection(process, Approvals(), scope)
    try {
        withTimeout(DEADLINE_MILLIS) { block(process, connection) }
    } finally {
        connection.close()
        scope.cancel()
    }
}

private val client = CodexClientInfo("kinuvo-test", "0")

val CodexProcessTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a handshake, a stream and two concurrent approvals run over a real process") {
        withFakeServer("turn") { _, connection ->
            assertEquals(CodexVersion(0, 178, 0), connection.initialize(client).version)
            val reply = connection.request("test/echo").jsonObject["replies"]!!.toString()
            assertEquals("""[{"id":"p-7","result":{"decision":"accept"}},{"id":0,"result":{"decision":"decline"}}]""", reply)
            connection.close()
            assertEquals(listOf("Hi"), connection.notifications.let { flow -> mutableListOf<String>().also { out -> flow.collect { out += (it as CodexNotification.AgentMessageDelta).value.delta } } })
        }
    }

    test("the process dying loses the connection once, with a redacted stderr tail") {
        withFakeServer("stderr-die") { _, connection ->
            connection.initialize(client)
            val lost = connection.lost.await()
            assertEquals(CodexLost.Reason.Eof, lost.reason)
            assertTrue("[redacted]" in lost.stderrTail && "abc.def.ghi" !in lost.stderrTail && "someone" !in lost.stderrTail, lost.stderrTail)
            assertFailsWith<CodexLostException> { connection.request("late") }
        }
    }

    test("a malformed line is a protocol failure and kills the process") {
        withFakeServer("malformed") { process, connection ->
            connection.initialize(client)
            assertEquals(CodexLost.Reason.ProtocolFailure, connection.lost.await().reason)
            process.awaitExit()
        }
    }

    test("a line over the limit is a protocol failure and kills the process") {
        withFakeServer("oversized", maxLineBytes = 1024) { process, connection ->
            connection.initialize(client)
            val lost = connection.lost.await()
            assertEquals(CodexLost.Reason.ProtocolFailure, lost.reason)
            assertTrue("1024" in lost.detail)
            process.awaitExit()
        }
    }

    test("close kills the process tree") {
        withFakeServer("child") { _, connection ->
            connection.initialize(client)
            val pid = assertIs<JsonObject>(connection.request("test/pid"))["pid"]!!.jsonPrimitive.long
            val handle = ProcessHandle.of(pid).get()
            assertTrue(handle.isAlive)
            connection.close()
            withContext(Dispatchers.IO) { handle.onExit().get(10, TimeUnit.SECONDS) }
            assertTrue(!handle.isAlive)
        }
    }

    test("a process whose start was overtaken by cancellation is killed, not dropped") {
        val marker = "kinuvo-leak-${Uuid.random()}"
        lateinit var job: Job
        val cancelling = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>> get() { job.cancel(); return emptySet() }
        }
        job = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.LAZY) {
            processLauncher(Dispatchers.IO).start(listOf("sh", "-c", "sleep 600", marker), null, cancelling)
        }
        job.start()
        withTimeout(DEADLINE_MILLIS) { job.join() }
        assertTrue(job.isCancelled)
        val survivors = ProcessHandle.current().children().filter { child -> child.info().arguments().orElse(emptyArray()).contains(marker) }.toList()
        try {
            withTimeout(DEADLINE_MILLIS) { while (survivors.any { it.isAlive }) delay(10) }
        } finally {
            survivors.forEach { it.destroyForcibly() }
        }
    }
}
