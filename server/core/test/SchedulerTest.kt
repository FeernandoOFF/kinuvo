package kinuvo.server

import kinuvo.sources.Sources
import kinuvo.sources.clockOf
import kinuvo.sources.system



import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.*

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.protocol.tool.ToolNames
import kotlin.time.Duration.Companion.milliseconds
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.approval.approval
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.routine.RoutineApprovals
import kinuvo.protocol.routine.RoutineRan
import kinuvo.protocol.routine.RoutineSpec
import kinuvo.server.routines.with
import kinuvo.protocol.routine.RunStatus
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.withWrittenAt
import kinuvo.protocol.session.isRecord
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.routine.Trigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.uuid.Uuid
import kinuvo.server.store.AgentFiles
import kotlinx.datetime.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class SchedulerTestFixture {
    val home = Path(SystemTemporaryDirectory, "harness-scheduler-${Uuid.random()}")
    var reply = "Here's your brief"
    var toolCall: Pair<String, String>? = null
    var hang = false
    /** Runs while the model is replying, e.g. to act like the user mid-run. */
    var during: suspend () -> Unit = {}
    val model = scriptedModel { prompt, _ ->
        val history = prompt.messages
        val call = toolCall
        if (hang) return@scriptedModel flow<StreamFrame> { awaitCancellation() }
        if (call != null && history.toolResults.isEmpty()) flowOf(StreamFrame.ToolCallComplete("c1", call.first, call.second), StreamFrame.End())
        else flow { during(); emit(StreamFrame.TextDelta(reply)); emit(StreamFrame.End()) }
    }
    var now = 1_790_000_000_000L
    val harness = runBlocking { testRuntime(ServerInstallation.assemble(AgentFiles(home), sources = Sources.system().copy(clock = clockOf { now }), database = inMemoryDatabase), modelFactory = { model }, routineApprovalWait = 200.milliseconds) }.apply { timeZone = TimeZone.UTC }
    val agent = runBlocking { harness.store.agents().single() }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ran = mutableListOf<RoutineRan>()
    val runs = Runs(harness.log, scope, harness.native, harness.sources.ids)
    val scheduler = Scheduler(harness, runs, scope, onRan = { ran += it }, clock = { now })

    fun tearDown() = runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin(); harness.close(); kinuvo.server.plugin.deleteTree(home) }

    fun nothingNew() { toolCall = ToolNames.ROUTINE_REPORT to """{"outcome":"nothing_new"}""" }
    fun report(summary: String) { toolCall = ToolNames.ROUTINE_REPORT to """{"outcome":"report","summary":"$summary"}""" }

    suspend fun tickAndWait() = withTimeout(10_000) { scheduler.tick(); scheduler.idle() }
    suspend fun routine(id: String) = harness.routines.get(agent, id)!!
}

val SchedulerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SchedulerTestFixture() } closeWith { tearDown() } asContextForEach {
        test("due routine runs in its own session") {
            with(it) {
                val r = harness.routines.create(agent, "Brief", "Summarize the news", Trigger.Every(60))
                now += 60 * 60_000
                tickAndWait()

                val done = routine(r.id)
                assertEquals(RunStatus.Ok, done.lastStatus)
                assertEquals(now + 60 * 60_000, done.nextRunAt)
                val session = harness.log.session(agent.id, done.lastSessionId!!)
                assertEquals("Brief", session.title)
                assertEquals(r.id, session.routine?.id)
                val sent = harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.UserMessage>().single()
                assertTrue("Summarize the news" in sent.text && "every 60m" in sent.text, sent.text)
                assertEquals(r.id, sent.routine?.id)
                assertEquals(listOf(RunStatus.Ok), ran.map { it.status })
                assertEquals("Here's your brief", ran.single().summary, "Without a report, the reply is what the user hears")
                assertEquals(listOf(session.id), harness.log.page(agent.id, null, 10).sessions.map { it.id }, "A run with a reply joins the chats")
                assertEquals(1, harness.log.page(agent.id, null, 10, r.id).sessions.size)
            }
        }

        test("silent run stays in the routines history only") {
            with(it) {
                nothingNew()
                val r = harness.routines.create(agent, "Watch", "Check the site", Trigger.Every(5))
                now += 5 * 60_000
                tickAndWait()

                assertEquals(RunStatus.Silent, routine(r.id).lastStatus)
                assertEquals(listOf(routine(r.id).lastSessionId), harness.log.page(agent.id, null, 10, r.id).sessions.map { it.id })
                assertTrue(harness.log.page(agent.id, null, 10).sessions.isEmpty())
                assertTrue(ran.isEmpty())
                assertNull(routine(r.id).lastReport)
                assertEquals(SessionEntry.Outcome(false), harness.store.entries(agent.id, routine(r.id).lastSessionId!!).last { !it.isRecord }.withWrittenAt(null))
            }
        }

        test("reported summary is told and the next run sees it") {
            with(it) {
                report("Rent is due tomorrow")
                val r = harness.routines.create(agent, "Bills", "Check my bills", Trigger.Every(60))
                now += 60 * 60_000
                tickAndWait()

                assertEquals("Rent is due tomorrow", routine(r.id).lastReport)
                assertEquals(listOf(RunStatus.Ok to "Rent is due tomorrow"), ran.map { it.status to it.summary })
                toolCall = null
                now += 60 * 60_000
                tickAndWait()
                val second = harness.store.entries(agent.id, routine(r.id).lastSessionId!!).filterIsInstance<SessionEntry.UserMessage>().single().text
                assertTrue("told the user: Rent is due tomorrow." in second && "Check my bills" in second, second)
            }
        }

        test("heartbeat works its checklist through the routine strategy") {
            with(it) {
                report("The invoice is overdue")
                harness.routines.update(agent, "heartbeat") { it.copy(enabled = true, prompt = "- anything overdue?", activeHours = null) }
                now += 60 * 60_000
                tickAndWait()

                val beat = routine("heartbeat")
                assertEquals(RunStatus.Ok, beat.lastStatus)
                val entries = harness.store.entries(agent.id, beat.lastSessionId!!)
                val sent = entries.filterIsInstance<SessionEntry.UserMessage>().single().text
                assertTrue("## HEARTBEAT.md" in sent && "- anything overdue?" in sent && "routine_report" in sent, sent)
                assertEquals(SessionEntry.Outcome(true, "The invoice is overdue"), entries.last { it !is SessionEntry.Details && !it.isRecord }.withWrittenAt(null))
                assertEquals("The invoice is overdue", ran.single().summary)
            }
        }

        test("unanswered approval is skipped after the wait and reported") {
            with(it) {
                toolCall = "skill_manage" to """{"action":"create","name":"x","content":"---\nname: x\ndescription: d\n---\nbody"}"""
                val r = harness.routines.create(agent, "Unattended", "Make a skill", Trigger.Every(60))
                now += 60 * 60_000
                tickAndWait()

                assertEquals(RunStatus.Ok, routine(r.id).lastStatus)
                val result = harness.store.entries(agent.id, routine(r.id).lastSessionId!!).filterIsInstance<SessionEntry.ToolResult>().single()
                assertTrue(result.isError && result.output.endsWith("; skipped"), result.output)
                assertEquals("Here's your brief\nSkipped, no Approval: skill_manage", ran.single().summary)
            }
        }

        test("approval answered in time runs the call") {
            with(it) {
                toolCall = "skill_manage" to """{"action":"create","name":"x","content":"---\nname: x\ndescription: d\n---\nbody"}"""
                harness.log.onEvent { _, _, event -> event.approval?.let { harness.approvals.respond(it.id, ApprovalDecision.AllowOnce) } }
                val r = harness.routines.create(agent, "Attended", "Make a skill", Trigger.Every(60))
                now += 60 * 60_000
                tickAndWait()

                val result = harness.store.entries(agent.id, routine(r.id).lastSessionId!!).filterIsInstance<SessionEntry.ToolResult>().single()
                assertTrue(!result.isError, result.output)
                assertEquals("Here's your brief", ran.single().summary)
            }
        }

        test("running run is shown on the routine") {
            with(it) {
                hang = true
                val r = harness.routines.create(agent, "Brief", "Summarize", Trigger.Every(60))
                now += 60 * 60_000
                scheduler.tick()
                awaitCondition("the routine to run") { routine(r.id).lastStatus == RunStatus.Running }
                val session = routine(r.id).lastSessionId!!
                assertEquals(now, routine(r.id).lastRunAt)
                assertEquals(session, harness.log.page(agent.id, null, 10, r.id).sessions.single().id)
                withTimeout(10_000) { runs.stop(session); scheduler.idle() }
            }
        }

        test("stopping when the routine becomes running stops the reserved session") {
            with(it) {
                hang = true
                val r = harness.routines.create(agent, "Brief", "Summarize", Trigger.Every(60))
                harness.routines.onChange { _, routines ->
                    routines.firstOrNull { it.id == r.id && it.lastStatus == RunStatus.Running }
                        ?.lastSessionId?.let(runs::stop)
                }
                now += 60 * 60_000
                tickAndWait()
                assertEquals(RunStatus.Stopped, routine(r.id).lastStatus)
                assertTrue(runs.sessions().isEmpty())
            }
        }

        test("settings picked during a silent run are kept") {
            with(it) {
                nothingNew()
                val session = harness.newSession(agent).id
                harness.store.append(agent.id, session, SessionEntry.UserMessage("hi"))
                val before = harness.store.entries(agent.id, session)
                val picked = SessionSettings(model = "gpt-test")
                during = { harness.configure(agent, session, picked) }
                harness.routines.create(agent, "Watch", "Check", Trigger.Every(5)) { it.copy(sessionId = session) }
                now += 5 * 60_000
                tickAndWait()

                assertEquals((before + SessionEntry.Settings(picked)).map { it.withWrittenAt(null) }, harness.store.entries(agent.id, session).filterNot { it is SessionEntry.Discarded || it.isRecord }.map { it.withWrittenAt(null) })
                assertEquals(picked, harness.store.session(agent.id, session).settings)
            }
        }

        test("silent run in an attached session is removed from it") {
            with(it) {
                nothingNew()
                val session = harness.newSession(agent).id
                harness.store.append(agent.id, session, SessionEntry.UserMessage("hi"))
                val before = harness.store.entries(agent.id, session)
                val r = harness.routines.create(agent, "Watch", "Check", Trigger.Every(5)) { it.copy(sessionId = session) }
                now += 5 * 60_000
                tickAndWait()

                assertEquals(RunStatus.Silent, routine(r.id).lastStatus)
                assertEquals(before, harness.store.entries(agent.id, session).filterNot { it is SessionEntry.Discarded || it.isRecord })
            }
        }

        test("attached silent run keeps an answered routine in chats") {
            with(it) {
                val first = harness.routines.create(agent, "Brief", "Summarize", Trigger.Every(60))
                now += 60 * 60_000
                tickAndWait()
                val session = routine(first.id).lastSessionId!!
                val before = harness.store.entries(agent.id, session)
                val changes = mutableListOf<kinuvo.protocol.session.SessionInfo>()
                harness.log.onChange { if (it.id == session) changes += it }
                nothingNew()
                harness.routines.create(agent, "Watch", "Check", Trigger.Every(5)) { it.copy(sessionId = session) }
                now += 5 * 60_000
                tickAndWait()

                val after = harness.store.entries(agent.id, session)
                assertTrue(after.size > before.size)
                assertEquals(before.filterNot { it.isRecord }, after.filterNot { it is SessionEntry.Discarded || it.isRecord })
                assertTrue(changes.isNotEmpty() && changes.all { it.inChats })
                assertEquals(kinuvo.protocol.session.SessionStatus.Idle, changes.last().status)
                assertEquals(listOf(session), harness.log.page(agent.id, null, 10).sessions.map { it.id })
                harness.log.truncate(agent.id, session, 1)
                assertEquals(false, changes.last().inChats)
            }
        }

        test("missed runs catch up once within grace and skip older ones") {
            with(it) {
                val r = harness.routines.create(agent, "Hourly", "Check", Trigger.Every(60))
                now += 3 * 60 * 60_000 + 10 * 60_000 // three slots missed, the last one 10 minutes ago
                tickAndWait()
                assertEquals(RunStatus.Ok, routine(r.id).lastStatus)
                assertEquals(1, harness.store.sessions(agent.id).size)

                now += 60 * 60_000 + 40 * 60_000 // past the next slot's 30-minute grace
                tickAndWait()
                assertEquals(RunStatus.Skipped, routine(r.id).lastStatus)
                assertEquals(1, harness.store.sessions(agent.id).size)
                assertTrue(routine(r.id).nextRunAt!! > now)
            }
        }

        test("one shot runs once then turns off") {
            with(it) {
                val r = harness.routines.create(agent, "Call", "Remind me to call", Trigger.Once(now + 60_000))
                now += 5 * 60_000
                tickAndWait()
                tickAndWait()

                assertEquals(RunStatus.Ok, routine(r.id).lastStatus)
                assertEquals(false, routine(r.id).enabled)
                assertEquals(1, harness.store.sessions(agent.id).size)
            }
        }

        test("deny mode answers approvals without waiting") {
            with(it) {
                toolCall = "skill_manage" to """{"action":"create","name":"x","content":"---\nname: x\ndescription: d\n---\nbody"}"""
                val r = harness.routines.create(agent, "Unattended", "Make a skill", Trigger.Every(60)) { it.copy(approvals = RoutineApprovals.Deny) }
                now += 60 * 60_000
                tickAndWait()

                assertEquals(RunStatus.Ok, routine(r.id).lastStatus)
                val result = harness.store.entries(agent.id, routine(r.id).lastSessionId!!).filterIsInstance<SessionEntry.ToolResult>().single()
                assertTrue(result.isError && "denied" in result.output)
            }
        }

        test("run now works while paused and keeps the schedule") {
            with(it) {
                val r = harness.routines.create(agent, "Brief", "Summarize", Trigger.Every(60)) { it.copy(enabled = false) }
                harness.routines.update(agent, r.id) { it.copy(runRequested = true) }
                tickAndWait()

                assertEquals(RunStatus.Ok, routine(r.id).lastStatus)
                assertEquals(false, routine(r.id).runRequested)
                assertNull(routine(r.id).nextRunAt)
            }
        }

        test("replaying a run request after the scheduler took it runs the routine again") {
            with(it) {
                val r = harness.routines.create(agent, "Brief", "Summarize", Trigger.Every(60))
                harness.routines.update(agent, r.id) { it.copy(runRequested = true) }
                tickAndWait()
                val first = routine(r.id).lastSessionId
                assertEquals(false, routine(r.id).runRequested)

                harness.routines.update(agent, r.id) { it.copy(runRequested = true) }
                tickAndWait()
                assertEquals(2, ran.size)
                assertTrue(routine(r.id).lastSessionId != first)
            }
        }

        test("replaying an update re-enables a spent one-shot without a next run") {
            with(it) {
                val r = harness.routines.create(agent, "Call", "Remind me to call", Trigger.Once(now + 60_000)) { it.copy(enabled = false) }
                val enable = RoutineSpec(enabled = true)
                harness.routines.update(agent, r.id) { it.with(enable) }
                assertEquals(now + 60_000, routine(r.id).nextRunAt)
                now += 60_000
                tickAndWait()
                assertEquals(false, routine(r.id).enabled)
                assertEquals(1, ran.size)

                harness.routines.update(agent, r.id) { it.with(enable) }
                assertEquals(true, routine(r.id).enabled)
                assertNull(routine(r.id).nextRunAt)
                tickAndWait()
                assertEquals(1, ran.size)
            }
        }

        test("empty heartbeat is skipped") {
            with(it) {
                harness.routines.update(agent, "heartbeat") { it.copy(enabled = true) }
                now += 60 * 60_000
                tickAndWait()
                assertEquals(RunStatus.Skipped, routine("heartbeat").lastStatus)

                harness.routines.update(agent, "heartbeat") { it.copy(prompt = "- anything due?", activeHours = null) }
                nothingNew()
                now += 60 * 60_000
                tickAndWait()
                assertEquals(RunStatus.Silent, routine("heartbeat").lastStatus)
                assertNull(routine("heartbeat").lastSessionId)
                assertTrue(harness.store.sessions(agent.id).isEmpty(), "A silent Heartbeat leaves no Session")
            }
        }
    }
}
