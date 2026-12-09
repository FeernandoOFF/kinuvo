package kinuvo.server.routines

import kinuvo.server.routines.RoutineRunTestFixture.Deploy

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.toolSpec
import kinuvo.testing.server.AgentRun

import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.builtin.AgentRun
import kinuvo.server.ApprovalBroker
import kinuvo.server.ApprovalPolicy
import kinuvo.server.Approvals
import kinuvo.protocol.model.ModelTier
import kinuvo.server.TestHome
import kinuvo.server.Tolerance
import kinuvo.server.plugin.Tool
import kinuvo.testing.harness.scriptedModel
import kinuvo.testing.harness.toolResults
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.approval.approval
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.routine.Routine
import kinuvo.protocol.routine.RunStatus
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.withWrittenAt
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.routine.Trigger
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kinuvo.harness.ModelProfile

private class RoutineRunTestFixture {
    val home = TestHome()
    val agent = home.agent
    val store = home.store
    val routine = Routine("watch", agent.id, "Watch bills", "Check my bills", Trigger.Every(30), "UTC")
    val notified = mutableListOf<SessionEntry.Outcome>()
    val prompts = mutableListOf<List<Message>>()

    fun run(base: Routine = routine) = RoutineRun(base, { 1_790_000_000_000L }) { notified += it }

    fun RoutineReportTool.bound(): Tool = object : Tool by this { override val identity = ToolIdentity(PluginInstanceId("kinuvo.core"), descriptor.name) }

    class Deploy(risk: Risk = Risk.High) : Tool {
        var calls = 0
        override val risk = risk
        override val identity = ToolIdentity(PluginInstanceId("test.tools"), "deploy")
        override val descriptor = toolSpec("deploy", "Deploys")
        override suspend fun execute(args: JsonObject): String { calls++; return "deployed" }
    }

    /** Calls each of [calls] in turn, then replies [reply]. */
    fun model(vararg calls: Pair<String, String>, reply: String = "All checked.") = scriptedModel { prompt, _ ->
        prompts += prompt.messages
        val next = calls.getOrNull(prompt.messages.toolResults.size)
        if (next == null) flowOf(StreamFrame.TextDelta(reply), StreamFrame.End())
        else flowOf(StreamFrame.ToolCallComplete("c${prompt.messages.toolResults.size}", next.first, next.second), StreamFrame.End())
    }

    suspend fun execute(run: RoutineRun, model: kinuvo.harness.builtin.AgentModel, tools: List<Tool> = emptyList(), approvals: Approvals = Approvals.none()): List<AgentEvent> {
        val session = store.createSession(agent.id, "", run.ref)
        return AgentRun(agent, store, model, tools + RoutineReportTool(run).bound(), approvals = approvals, routine = run).run(session.id, run.routine.prompt).toList()
            .also { sessionId = session.id }
    }

    var sessionId = SessionId("")
    suspend fun entries() = store.entries(agent.id, sessionId)
}

val RoutineRunTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RoutineRunTestFixture() } asContextForEach {
        test("a report is saved with the session and notified", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val run = run()
                    val events = execute(run, model("routine_report" to """{"outcome":"report","summary":"Rent is due tomorrow"}""", reply = "Flagged the rent bill."))

                    assertIs<AgentEvent.RunFinished>(events.last())
                    assertEquals(listOf(SessionEntry.Outcome(true, "Rent is due tomorrow")), notified)
                    val entries = entries()
                    assertEquals(SessionEntry.Outcome(true, "Rent is due tomorrow"), entries.last().withWrittenAt(null))
                    assertEquals("Flagged the rent bill.", entries.filterIsInstance<SessionEntry.AssistantMessage>().last().text)
                    val sent = entries.filterIsInstance<SessionEntry.UserMessage>().single()
                    assertEquals(run.ref, sent.routine)
                    assertTrue("Check my bills" in sent.text && "(UTC), every 30m" in sent.text)
                    assertTrue(store.session(agent.id, sessionId).inChats)
                }
            }
        }

        test("nothing new sends no notification but the session keeps the run", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val run = run()
                    val events = execute(run, model("routine_report" to """{"outcome":"nothing_new"}""", reply = "Nothing changed."))

                    assertIs<AgentEvent.RunFinished>(events.last())
                    assertTrue(notified.isEmpty())
                    val entries = entries()
                    assertEquals(SessionEntry.Outcome(false), entries.last().withWrittenAt(null))
                    assertEquals("Nothing changed.", entries.filterIsInstance<SessionEntry.AssistantMessage>().last().text)
                    assertEquals(false, store.session(agent.id, sessionId).inChats)
                }
            }
        }

        test("a run that never reports tells the user its reply", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    execute(run(), model(reply = "Paid the invoice."))
                    assertEquals(listOf(SessionEntry.Outcome(true, "Paid the invoice.")), notified)
                }
            }
        }

        test("a report needs a summary", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val run = run()
                    execute(run, model("routine_report" to """{"outcome":"report"}""", "routine_report" to """{"outcome":"nothing_new"}"""))
                    assertEquals(listOf("Error: Give a summary to report", "Recorded."), entries().filterIsInstance<SessionEntry.ToolResult>().map { it.output })
                    assertTrue(notified.isEmpty())
                }
            }
        }

        test("the next run sees how the previous one ended", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    suspend fun firstMessage(previous: Routine): String {
                        prompts.clear()
                        execute(run(previous), model(reply = "ok"))
                        return prompts.first().filterIsInstance<Message.User>().first().textContent()
                    }
                    val at = 1_789_990_000_000L
                    val reported = firstMessage(routine.copy(lastRunAt = at, lastStatus = RunStatus.Ok, lastReport = "Rent is due tomorrow"))
                    assertTrue("Last run, 2026-09-21 11:" in reported && "told the user: Rent is due tomorrow." in reported, reported)
                    assertTrue("found nothing new." in firstMessage(routine.copy(lastRunAt = at, lastStatus = RunStatus.Silent)))
                    assertTrue("failed: timeout." in firstMessage(routine.copy(lastRunAt = at, lastStatus = RunStatus.Error, lastError = "timeout")))
                    assertTrue("Last run" !in firstMessage(routine))
                }
            }
        }

        test("an approval nobody answers is skipped and the run mentions it", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val run = run()
                    val deploy = Deploy()
                    val approvals = Approvals(ApprovalPolicy(agent, home.trustRules, Tolerance.Relaxed), ApprovalBroker(), wait = 50.milliseconds, skipped = { run.skipped += it })
                    val events = execute(run, model("deploy" to "{}", "routine_report" to """{"outcome":"nothing_new"}""", reply = "Done."), listOf(deploy), approvals)

                    assertIs<AgentEvent.RunFinished>(events.last(), events.last().toString())
                    assertEquals(0, deploy.calls)
                    assertTrue(events.any { it.approval != null })
                    assertEquals(false, events.filterIsInstance<AgentEvent.InteractionResolved>().single().allowed)
                    val result = entries().filterIsInstance<SessionEntry.ToolResult>().first()
                    assertTrue(result.isError && result.output.startsWith("No answer within") && result.output.endsWith("; skipped"), result.output)
                    assertEquals(listOf(SessionEntry.Outcome(true, "Skipped, no Approval: deploy")), notified)
                }
            }
        }

        test("an approval answered in time runs the call", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val run = run()
                    val deploy = Deploy()
                    val broker = ApprovalBroker()
                    val approvals = Approvals(ApprovalPolicy(agent, home.trustRules, Tolerance.Relaxed), broker, wait = 30.minutes, skipped = { run.skipped += it })
                    val session = store.createSession(agent.id, "", run.ref)
                    val model = model("deploy" to "{}", "routine_report" to """{"outcome":"nothing_new"}""")
                    AgentRun(agent, store, model, listOf(deploy, RoutineReportTool(run).bound()), approvals = approvals, routine = run).run(session.id, "go").collect {
                        it.approval?.let { approval -> assertTrue(broker.respond(approval.id, ApprovalDecision.AllowOnce)) }
                    }

                    assertEquals(1, deploy.calls)
                    assertTrue(run.skipped.isEmpty())
                    assertTrue(notified.isEmpty())
                    assertEquals(listOf("deployed", "Recorded."), store.entries(agent.id, session.id).filterIsInstance<SessionEntry.ToolResult>().map { it.output })
                }
            }
        }

        test("stopping a run records no outcome and closes its calls", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val run = run()
                    val session = store.createSession(agent.id, "", run.ref)
                    val slow = object : Tool {
                        override val descriptor = toolSpec("slow", "never finishes")
                        override suspend fun execute(args: JsonObject): String = kotlinx.coroutines.awaitCancellation()
                    }
                    val stuck = scriptedModel { _, _ -> flowOf(StreamFrame.ToolCallComplete("c1", "slow", "{}"), StreamFrame.End()) }
                    AgentRun(agent, store, stuck, listOf(slow, RoutineReportTool(run)), routine = run).run(session.id, "go").first { it is AgentEvent.ToolCallStart }

                    assertEquals(SessionEntry.ToolResult(ToolCallId("c1"), "slow", "Cancelled by user", isError = true), store.entries(agent.id, session.id).last().withWrittenAt(null))
                    assertTrue(store.entries(agent.id, session.id).none { it is SessionEntry.Outcome })
                    assertTrue(notified.isEmpty())
                    assertNull(run.outcome)
                }
            }
        }

        test("routine runs answer at the tool call limit", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var calls = 0
                    val loop = scriptedModel { _, tools ->
                        calls++
                        if (tools.isEmpty()) return@scriptedModel flowOf(StreamFrame.TextDelta("Done"), StreamFrame.End())
                        flowOf(StreamFrame.ToolCallComplete("c$calls", "deploy", "{}"), StreamFrame.End())
                    }
                    val run = run()
                    val session = store.createSession(agent.id, "", run.ref)
                    val events = AgentRun(agent, store, loop, listOf(Deploy(Risk.Low)), routine = run, profile = ModelProfile.of(ModelTier.Micro)).run(session.id, run.routine.prompt).toList()
                    assertEquals(3, calls)
                    assertIs<AgentEvent.RunFinished>(events.last())
                }
            }
        }
    }
}
