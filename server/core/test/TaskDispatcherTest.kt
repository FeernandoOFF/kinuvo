package kinuvo.server

import kinuvo.sources.system

import kinuvo.sources.Sources

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.server.tasks.createOrThrow
import kinuvo.server.execution.Admission
import kinuvo.server.tasks.updateOrThrow
import kinuvo.server.tasks.getOrThrow
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.agent.AgentId
import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.ExecutionBroker
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionState
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.board.TaskStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.uuid.Uuid
import kinuvo.server.store.AgentFiles
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class TaskDispatcherTestFixture {

    fun cleanup() = runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin(); harness.close(); kinuvo.server.plugin.deleteTree(home) }
    val home = Path(SystemTemporaryDirectory, "harness-tasks-${Uuid.random()}")
    var finish = true
    var fail = false
    val model = scriptedModel { prompt, tools ->
        val history = prompt.messages
        assertTrue(tools.any { it.name == "tasks" })
        val prompt = history.filterIsInstance<Message.User>().first().textContent()
        val id = Regex("""\[Task ([^\]]+)]""").find(prompt)!!.groupValues[1]
        if (fail) flow {
            emit(StreamFrame.TextDelta("Partial reply"))
            error("Model failed")
        } else if (finish && history.toolResults.isEmpty()) flowOf(
            StreamFrame.TextDelta("Working on it."),
            StreamFrame.ToolCallComplete("c1", "tasks", """{"action":"update","id":"$id","status":"done"}"""), StreamFrame.End(),
        ) else flowOf(StreamFrame.TextDelta("On it."), StreamFrame.End())
    }
    val harness = runBlocking { testRuntime(ServerInstallation.assemble(AgentFiles(home), sources = Sources.system(), database = inMemoryDatabase), modelFactory = { model }) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runs = Runs(harness.log, scope, harness.native, harness.sources.ids)
    val dispatcher = TaskDispatcher(harness, runs, scope)
}

val TaskDispatcherTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TaskDispatcherTestFixture() } closeWith { cleanup() } asContextForEach {
        test("agents work on ready tasks") {
            with(it) {
                val agent = harness.store.agents().single()
                harness.store.saveConfig(agent, agent.config.copy(tools = emptyList()))
                val done = harness.tasks.createOrThrow("Renew passport", notes = "Original instructions", assignee = AgentId("default"))
                finish = false
                dispatcher.tick()
                awaitCondition("the first run to finish") { harness.tasks.getOrThrow(done.id).let { it.status != TaskStatus.InProgress && it.sessionIds.isNotEmpty() } }
                assertEquals(TaskStatus.Waiting, harness.tasks.getOrThrow(done.id).status)
                assertEquals("Original instructions\n\n${agent.name}: On it.", harness.tasks.getOrThrow(done.id).notes)

                harness.tasks.updateOrThrow(done.id, status = TaskStatus.Todo)
                finish = true
                dispatcher.tick()
                awaitCondition("the second run to finish") { harness.tasks.getOrThrow(done.id).sessionIds.let { it.size >= 2 && !runs.isActive(it.last()) } }
                val task = harness.tasks.all(includeDone = true).single()
                assertEquals(TaskStatus.Done, task.status)
                assertEquals("Original instructions\n\n${agent.name}: On it.\n\n${agent.name}: On it.", task.notes)
                assertTrue(harness.tasks.all().isEmpty())

                harness.tasks.createOrThrow("Unassigned", assignee = AgentId(""))
                dispatcher.tick()
                assertTrue(harness.tasks.all().single().sessionIds.isEmpty())
            }
        }

        test("replaying a reopen after the dispatcher moved the task on starts another run") {
            with(it) {
                val agent = harness.store.agents().single()
                harness.store.saveConfig(agent, agent.config.copy(tools = emptyList()))
                val task = harness.tasks.createOrThrow("Renew passport", assignee = AgentId("default"))
                finish = false
                suspend fun runOnce(sessions: Int) {
                    dispatcher.tick()
                    awaitCondition("run $sessions to finish") { harness.tasks.getOrThrow(task.id).let { t -> t.sessionIds.size == sessions && t.status == TaskStatus.Waiting && !runs.isActive(t.sessionIds.last()) } }
                }
                runOnce(1)

                harness.tasks.updateOrThrow(task.id, status = TaskStatus.Todo)
                runOnce(2)
                harness.tasks.updateOrThrow(task.id, status = TaskStatus.Todo)
                runOnce(3)
            }
        }

        test("failed runs keep partial replies in the session") {
            with(it) {
                val agent = harness.store.agents().single()
                harness.store.saveConfig(agent, agent.config.copy(tools = emptyList()))
                val task = harness.tasks.createOrThrow("Research", notes = "Original instructions", assignee = AgentId("default"))
                fail = true
                dispatcher.tick()
                awaitCondition("the run to finish") { harness.tasks.getOrThrow(task.id).sessionIds.let { it.isNotEmpty() && !runs.isActive(it.last()) } }
                assertEquals(TaskStatus.Waiting, harness.tasks.getOrThrow(task.id).status)
                assertEquals("Original instructions", harness.tasks.getOrThrow(task.id).notes)
            }
        }

        test("runs count while preparing and release when preparation fails") {
            with(it) {
                val agent = harness.store.agents().first()
                val session = harness.newSession(agent)
                val preparing = kotlinx.coroutines.CompletableDeferred<Unit>()
                val failing = object : ExecutionFactory {
                    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession { preparing.await(); error("no session") }
                }
                val failingRuns = Runs(harness.log, scope, failing, harness.sources.ids)
                val started = scope.async {
                    kotlin.runCatching { failingRuns.admit(session.id, Admission(agent, ExecutionInput("hi"))) }
                }
                awaitCondition("the run to be counted", 5.seconds) { failingRuns.activity.value.runs == 1 }
                preparing.complete(Unit)
                assertTrue(started.await().isFailure)
                assertEquals(0, failingRuns.activity.value.runs)
            }
        }
    }
}
