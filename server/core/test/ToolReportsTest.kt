package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.toolSpec
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolRun
import kinuvo.harness.builtin.tools.*
import kinuvo.server.tools.*
import kinuvo.harness.ToolReports
import kinuvo.harness.ToolTurn
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

val ToolReportsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("regular watch and background share the call", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val done = CompletableDeferred<String>()
            val reports = mutableListOf<SessionEntry.ToolReport>()
            val events = mutableListOf<AgentEvent>()
            val tool = object : Tool {
                override val descriptor = toolSpec("worker", "Work")
                override suspend fun execute(args: JsonObject) = "regular"
                override suspend fun execute(args: JsonObject, callId: String, run: ToolRun): String {
                    run.progress("first")
                    run.progress("second")
                    return run.background("started") { done.await() }
                }
            }
            val executor = ToolService(listOf(tool), reports = ToolReports(this) { reports += it })
            assertEquals("regular", tool.execute(JsonObject(emptyMap())))
            assertEquals("started", executor.invoke(SessionEntry.ToolCall(ToolCallId("1"), "worker", "{}"), ToolTurn(emit = { events += it })).output)
            runCurrent()
            assertTrue(reports.isEmpty())
            assertEquals(listOf("first", "second", "started"), events.filterIsInstance<AgentEvent.ToolCallResult>().map { it.content })
            done.complete("finished")
            runCurrent()
            assertEquals(listOf(SessionEntry.ToolReport("worker", ToolCallId("1"), "finished")), reports)
        }
    }

    test("failure reports once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val reports = mutableListOf<SessionEntry.ToolReport>()
            ToolReports(this) { reports += it }.start("worker", "call") { error("broken") }
            runCurrent()
            assertEquals("Failed: broken", reports.single().content)
        }
    }
}
