package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.home.*
import kinuvo.protocol.board.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.*
import kotlin.time.Instant

private class TodayTestFixture {
    val now = Instant.parse("2026-10-27T12:00:00Z").toEpochMilliseconds()
    val utc = TimeZone.UTC
    val minute = 60_000L
    val hour = 60 * minute

    fun session(id: String, status: SessionStatus = SessionStatus.Idle, agent: String = "a") = SessionInfo(SessionId(id), AgentId(agent), "Session $id", status)
    fun routine(id: String, agent: String = "a", enabled: Boolean = true, next: Long? = null, lastAt: Long? = null, status: RunStatus? = null, last: String? = null) =
        Routine(id, AgentId(agent), "Routine $id", "prompt", Trigger.Every(60), "UTC", enabled, nextRunAt = next, lastRunAt = lastAt, lastStatus = status, lastSessionId = last?.let(::SessionId))
    fun task(id: String, status: TaskStatus = TaskStatus.Todo, due: String? = null, sessions: List<String> = emptyList()) =
        TaskInfo(id, "list", "List", "Task $id", due = due, status = status, sessionIds = sessions.map(::SessionId))
    fun today(
        sessions: Map<AgentId, List<SessionInfo>> = emptyMap(),
        routines: Map<AgentId, List<Routine>> = emptyMap(),
        tasks: List<TaskInfo>? = emptyList(),
        finished: Set<SessionId> = emptySet(),
        zone: TimeZone = utc,
    ) = Today.of(now, zone, sessions, routines, tasks, finished)
}

val TodayTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TodayTestFixture() } asContextForEach {
        test("date is the day in the given time zone") {
            with(it) {
                assertEquals(LocalDate(2026, 10, 27), today().date)
                assertEquals(LocalDate(2026, 10, 28), today(zone = TimeZone.of("Pacific/Auckland")).date)
                assertEquals(LocalDate(2026, 10, 27), today(zone = TimeZone.of("America/Los_Angeles")).date)
            }
        }

        test("needs you lists waiting sessions and only tasks no waiting session covers") {
            with(it) {
                val result = today(
                    sessions = mapOf(AgentId("a") to listOf(session("s1", SessionStatus.Waiting), session("s2")), AgentId("b") to listOf(session("s1", SessionStatus.Waiting, "b"), session("s9", SessionStatus.Waiting, "b"))),
                    tasks = listOf(
                        task("covered", TaskStatus.Waiting, sessions = listOf("s1")),
                        task("alone", TaskStatus.Waiting),
                        task("idleSession", TaskStatus.Waiting, sessions = listOf("s2")),
                        task("todo"),
                    ),
                )
                assertEquals(listOf("s1", "s9"), result.needsYou.filterIsInstance<Attention.Waiting>().map { it.session.id.value })
                assertEquals(listOf("alone", "idleSession"), result.needsYou.filterIsInstance<Attention.TaskWaiting>().map { it.task.id })
                assertEquals(4, result.needsYou.size)
                assertIs<Attention.Waiting>(result.needsYou.first())
            }
        }

        test("running lists running sessions and routines that only the routine says run") {
            with(it) {
                val result = today(
                    sessions = mapOf(AgentId("a") to listOf(session("s1", SessionStatus.Running), session("s2"))),
                    routines = mapOf(AgentId("a") to listOf(
                        routine("listed", status = RunStatus.Running, last = "s1"),
                        routine("only", status = RunStatus.Running, last = "s7"),
                        routine("noSession", status = RunStatus.Running),
                        routine("done", status = RunStatus.Ok, last = "s2"),
                    )),
                )
                assertEquals(listOf("s1", "s7"), result.running.map { it.sessionId.value })
                assertEquals("Session s1", result.running[0].title)
                assertNotNull(result.running[0].session)
                assertNull(result.running[0].routine)
                assertEquals("Routine only", result.running[1].title)
                assertEquals("only", result.running[1].routine?.id)
                assertNull(result.running[1].session)
            }
        }

        test("next sorts enabled upcoming runs and keeps ones just missed") {
            with(it) {
                val result = today(routines = mapOf(AgentId("a") to listOf(
                    routine("late", next = now + hour),
                    routine("soon", next = now + 30 * minute),
                    routine("disabled", enabled = false, next = now + 10 * minute),
                    routine("past", next = now - 5 * minute),
                    routine("justNow", next = now - 30_000),
                    routine("none"),
                ), AgentId("b") to listOf(routine("tomorrow", "b", next = now + 24 * hour))))
                assertEquals(listOf("justNow", "soon", "late", "tomorrow"), result.next.map { it.routine.id })
                assertEquals(LocalDate(2026, 10, 27), result.next[1].day)
                assertEquals(LocalDate(2026, 10, 28), result.next.last().day)
                assertEquals(now + 30 * minute, result.next[1].at)
            }
        }

        test("next days follow the time zone and are capped at eight") {
            with(it) {
                val routines = (1..10).map { routine("r$it", next = now + it * hour) }
                val result = today(routines = mapOf(AgentId("a") to routines), zone = TimeZone.of("Pacific/Auckland"))
                assertEquals((1..8).map { "r$it" }, result.next.map { it.routine.id })
                assertEquals(LocalDate(2026, 10, 28), result.next.first().day)
            }
        }

        test("due covers overdue through the next seven days without done or undated tasks") {
            with(it) {
                val result = today(tasks = listOf(
                    task("edge", due = "2026-11-03"),
                    task("beyond", due = "2026-11-04"),
                    task("today", due = "2026-10-27"),
                    task("overdue", due = "2026-10-20"),
                    task("done", TaskStatus.Done, due = "2026-10-20"),
                    task("none"),
                    task("junk", due = "soon"),
                    task("timed", due = "2026-10-28T09:00:00Z"),
                ))
                val due = assertNotNull(result.due)
                assertEquals(listOf("overdue", "today", "timed", "edge"), due.map { it.task.id })
                assertEquals(listOf(true, false, false, false), due.map { it.overdue })
                assertEquals(LocalDate(2026, 10, 28), due[2].date)
            }
        }

        test("due is null until tasks load and empty without any") {
            with(it) {
                assertNull(today(tasks = null).due)
                assertEquals(emptyList(), today(tasks = emptyList()).due)
                assertEquals(emptyList(), today(tasks = null).needsYou)
            }
        }

        test("due uses the local day") {
            with(it) {
                val tasks = listOf(task("t", due = "2026-10-27"))
                assertFalse(today(tasks = tasks).due!!.single().overdue)
                assertTrue(today(tasks = tasks, zone = TimeZone.of("Pacific/Auckland")).due!!.single().overdue)
            }
        }

        test("results keep recent finished routine runs and finished sessions") {
            with(it) {
                val since = now - 48 * hour
                val result = today(
                    sessions = mapOf(AgentId("a") to listOf(session("done1"), session("done2"), session("never"))),
                    routines = mapOf(AgentId("a") to listOf(
                        routine("ok", lastAt = now - hour, status = RunStatus.Ok, last = "done2"),
                        routine("error", lastAt = now - 3 * hour, status = RunStatus.Error, last = "x"),
                        routine("stopped", lastAt = since, status = RunStatus.Stopped, last = "y"),
                        routine("old", lastAt = since - 1, status = RunStatus.Ok, last = "z"),
                        routine("skipped", lastAt = now - hour, status = RunStatus.Skipped, last = "z"),
                        routine("silent", lastAt = now - hour, status = RunStatus.Silent, last = "z"),
                        routine("running", lastAt = now - hour, status = RunStatus.Running, last = "z"),
                        routine("noSession", lastAt = now - hour, status = RunStatus.Ok),
                        routine("never", status = RunStatus.Ok, last = "z"),
                    )),
                    finished = setOf(SessionId("done1"), SessionId("done2")),
                )
                assertEquals(listOf("done1"), result.results.filterIsInstance<Outcome.Finished>().map { it.session.id.value })
                // A failed run leads, then finished Sessions, then the other runs newest first.
                assertEquals(listOf("error", "ok", "stopped"), result.results.filterIsInstance<Outcome.RoutineRun>().map { it.routine.id })
                assertIs<Outcome.Finished>(result.results[1])
                assertNull(result.results[1].at)
                assertEquals(now - hour, result.results[2].at)
                assertEquals(4, result.results.size)
            }
        }

        test("results are capped at six") {
            with(it) {
                val routines = (1..9).map { routine("r$it", lastAt = now - it * minute, status = RunStatus.Ok, last = "s$it") }
                val result = today(routines = mapOf(AgentId("a") to routines))
                assertEquals((1..6).map { "r$it" }, result.results.map { (it as Outcome.RoutineRun).routine.id })
            }
        }
    }
}
