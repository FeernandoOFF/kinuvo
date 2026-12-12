package kinuvo.plugins.exec

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kinuvo.protocol.session.SessionEntry
import kinuvo.server.tools.ToolService
import kinuvo.harness.ToolTurn
import kinuvo.harness.ToolReports
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.assertTrue
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.ToolCallId

private class BackgroundProcessTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val root = temporaryDirectories.create("bg").toFile()
    val backend = HostBackend(listOf(root), Sources.system().dispatchers.io)
    val tools = execTools(backend).associateBy { it.descriptor.name }
    suspend fun call(tool: String, vararg pairs: Pair<String, Any>) = tools.getValue(tool).execute(buildJsonObject {
        pairs.forEach { (k, v) -> when (v) { is Boolean -> put(k, v); else -> put(k, v.toString()) } }
    })
}

val BackgroundProcessTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { BackgroundProcessTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("watch timeout keeps output") {
            with(it) {
                val executor = ToolService(listOf(ShellTool(backend)))
                try {
                    val result = executor.invoke(SessionEntry.ToolCall(ToolCallId("watch"), "shell", """{"command":"echo partial; sleep 30","watch":true,"timeout":1}"""))
                    assertTrue("[timed out after 1s]" in result.output && "partial" in result.output, result.output)
                } finally { backend.close() }
            }
        }

        test("killed background reports once") {
            with(it) {
                val reports = Channel<SessionEntry.ToolReport>(Channel.UNLIMITED)
                val reporting = Job(coroutineContext.job)
                val executor = ToolService(execTools(backend), reports = ToolReports(CoroutineScope(coroutineContext + reporting)) { reports.send(it) })
                try {
                    executor.invoke(SessionEntry.ToolCall(ToolCallId("start"), "shell", """{"command":"echo partial; sleep 30","background":true}"""))
                    executor.invoke(SessionEntry.ToolCall(ToolCallId("kill"), "process_kill", """{"id":"bg1"}"""))
                    val report = withTimeout(10000) { reports.receive() }
                    assertTrue("killed" in report.content, report.content)
                    assertTrue(report.callId?.value == "start")
                    reporting.complete()
                    withTimeout(10_000) { reporting.join() }
                    assertTrue(reports.tryReceive().isFailure)
                } finally { backend.close() }
            }
        }

        test("shell reports completion through the generic run") {
            with(it) {
                val reports = Channel<SessionEntry.ToolReport>(1)
                val reporter = ToolReports(this) { reports.send(it) }
                val executor = ToolService(listOf(ShellTool(backend)), reports = reporter)
                try {
                    val result = executor.invoke(SessionEntry.ToolCall(ToolCallId("call"), "shell", """{"command":"echo completed; exit 7","background":true}"""))
                    assertTrue(result.output.startsWith("Started"))
                    val report = withTimeout(10000) { reports.receive() }
                    assertTrue("exit 7" in report.content && "completed" in report.content, report.content)
                } finally { backend.close() }
            }
        }

        test("watch shows output and returns the final result") {
            with(it) {
                val events = Channel<AgentEvent>(Channel.UNLIMITED)
                val executor = ToolService(listOf(ShellTool(backend)))
                try {
                    val call = async { executor.invoke(SessionEntry.ToolCall(ToolCallId("watch"), "shell", """{"command":"echo watching; while [ ! -e release ]; do sleep 0.05; done; echo done","watch":true}"""), ToolTurn(emit = { events.trySend(it) })) }
                    withTimeout(30000) {
                        do {
                            val shown = events.receive().let { it is AgentEvent.ToolCallResult && "watching" in it.content }
                        } while (!shown)
                    }
                    File(root, "release").createNewFile()
                    val result = withTimeout(30000) { call.await() }
                    assertTrue("exit 0" in result.output && "done" in result.output, result.output)
                } finally { backend.close() }
            }
        }

        test("start check and kill") {
            with(it) {
                val started = call("shell", "command" to "sleep 30", "background" to true)
                assertTrue("bg1" in started, started)
                assertTrue(call("process_output", "id" to "bg1").startsWith("[bg1 running]"))
                call("process_kill", "id" to "bg1")
                assertTrue(call("process_output", "id" to "bg1").startsWith("[bg1 stopped"))
            }
        }

        test("finished process reports output and exit") {
            with(it) {
                val reports = Channel<SessionEntry.ToolReport>(Channel.UNLIMITED)
                val reporting = Job(coroutineContext.job)
                val executor = ToolService(execTools(backend), reports = ToolReports(CoroutineScope(coroutineContext + reporting)) { reports.send(it) })
                executor.invoke(SessionEntry.ToolCall(ToolCallId("finished"), "shell", """{"command":"echo hi; echo done","background":true}"""))
                withTimeout(10_000) { reports.receive() }
                reporting.complete()
                withTimeout(10_000) { reporting.join() }
                val out = call("process_output", "id" to "bg1")
                assertTrue(out.startsWith("[bg1 stopped (exit 0)]") && "done" in out, out)
            }
        }

        test("close kills background processes") {
            with(it) {
                call("shell", "command" to "sleep 30", "background" to true)
                val p = backend.backgroundProcess("bg1")
                backend.close()
                assertTrue(!backend.status(p, 100).running)
            }
        }
    }
}
