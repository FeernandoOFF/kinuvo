package kinuvo.server.routines

import kinuvo.testing.testClock

import kotlin.random.Random

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.AgentDoc
import kinuvo.server.TestHome
import kinuvo.server.ApprovalPolicy
import kinuvo.server.plugin.PluginTools
import kinuvo.server.Tolerance
import kinuvo.server.Verdict
import kinuvo.server.plugin.ownedBy
import kinuvo.protocol.approval.FieldChange
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.server.plugin.readText
import kinuvo.protocol.routine.RoutineApprovals
import kinuvo.protocol.routine.Trigger
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.agent.AgentId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.datetime.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs

private class RoutinesTestFixture {
    val home = TestHome()
    val agent = home.agent
    val now = 1_790_000_000_000L
    val zone = TimeZone.of("Europe/Dublin")
    val routines = Routines(home.routineRepository, home.docs, defaultZone = { zone }, clock = { now }, random = Random(0))
    val changes = mutableListOf<AgentId>().also { list -> routines.onChange { agent, _ -> list += agent.id } }

    fun args(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
}

val RoutinesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RoutinesTestFixture() } asContextForEach {
        test("every agent has an off heartbeat", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val heartbeat = routines.list(agent).single()
                    assertTrue(heartbeat.heartbeat)
                    assertFalse(heartbeat.enabled)
                    assertNull(heartbeat.nextRunAt)
                    assertTrue(routines.remove(agent, Routines.HEARTBEAT_ID))
                    assertEquals(1, routines.list(agent).size)
                }
            }
        }

        test("heartbeat prompt is the checklist file", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    routines.update(agent, Routines.HEARTBEAT_ID) { it.copy(prompt = "- check mail", enabled = true) }
                    assertEquals("- check mail", home.docs.read(agent.id, AgentDoc.Heartbeat))
                    val heartbeat = routines.get(agent, Routines.HEARTBEAT_ID)!!
                    assertEquals("- check mail", heartbeat.prompt)
                    assertNotNull(heartbeat.nextRunAt)
                    assertFalse(home.files.routines(agent.id).readText().contains("check mail"))
                }
            }
        }

        test("create schedules and pause clears next run", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val r = routines.create(agent, "Brief", "Summarize", Trigger.Every(60))
                    assertEquals(now + 3_600_000, r.nextRunAt)
                    assertEquals(zone.id, r.timeZone)
                    val paused = routines.update(agent, r.id) { it.copy(enabled = false) }!!
                    assertNull(paused.nextRunAt)
                    assertEquals(listOf(agent.id, agent.id), changes)
                    assertTrue(routines.remove(agent, r.id))
                    assertNull(routines.get(agent, r.id))
                }
            }
        }

        test("invalid routines are rejected", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertFailsWith<IllegalArgumentException> { routines.create(agent, "x", "p", Trigger.Once(now - 1)) }
                    assertFailsWith<IllegalArgumentException> { routines.create(agent, "x", "p", Trigger.Cron("nope")) }
                    assertFailsWith<IllegalArgumentException> { routines.create(agent, "x", "p", Trigger.Every(5), "Mars/Base") }
                    assertEquals(1, routines.list(agent).size)
                }
            }
        }

        test("tool creates updates and attaches", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = ScheduleTool(agent, routines, { zone }, sessionId = SessionId("s1"), clock = { now })
                    tool.execute(args("action" to "create", "name" to "Brief", "prompt" to "Summarize", "cron" to "0 9 * * *", "active_hours" to "08:00-22:00"))
                    val r = routines.list(agent).single { !it.heartbeat }
                    assertEquals(Trigger.Cron("0 9 * * *"), r.trigger)
                    assertEquals("08:00", r.activeHours?.start)

                    val preview = tool.preview(args("action" to "update", "id" to r.id, "prompt" to "Summarize mail", "active_hours" to "none", "session" to "attach", "approvals" to "deny"))!!
                    assertEquals(listOf(FieldChange("Only between", "08:00-22:00", "Any time"),
                        FieldChange("Session", "A new one each run", "Continues this one"), FieldChange("Approvals", "Asks you", "Refused without asking"),
                        FieldChange("Prompt", "Summarize", "Summarize mail")), preview.changes)

                    tool.execute(args("action" to "update", "id" to r.id, "session" to "attach", "approvals" to "deny", "every" to "2h"))
                    val updated = routines.get(agent, r.id)!!
                    assertEquals("s1", updated.sessionId?.value)
                    assertEquals(RoutineApprovals.Deny, updated.approvals)
                    assertEquals(Trigger.Every(120), updated.trigger)

                    // Providers may send every optional parameter, blank when unused.
                    tool.execute(args("action" to "create", "id" to "", "name" to "Call", "prompt" to "Remind me", "at" to "2026-09-25T09:00", "every" to "", "cron" to "", "session" to "", "approvals" to ""))
                    assertTrue(routines.list(agent).any { it.name == "Call" && it.trigger is Trigger.Once })

                    tool.execute(args("action" to "update", "id" to r.id, "session" to "", "active_hours" to "none"))
                    assertEquals("s1", routines.get(agent, r.id)!!.sessionId?.value)
                    assertNull(routines.get(agent, r.id)!!.activeHours)
                }
            }
        }

        test("scheduling requires approval before increasing authority", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = PluginTools(listOf(ScheduleTool(agent, routines, { zone }, clock = testClock)))
                        .ownedBy(PluginInstanceId("kinuvo.core")).tools.single()
                    for (tolerance in Tolerance.entries) {
                        val policy = ApprovalPolicy(agent, home.trustRules, tolerance)
                        for (action in listOf("list", "pause", "remove", "create", "update", "resume", "run")) {
                            val verdict = policy.decide(tool, args("action" to action).toString())
                            val runs = when (tolerance) {
                                Tolerance.Strict -> false
                                Tolerance.Default -> action in listOf("list", "pause", "remove")
                                Tolerance.Relaxed -> action in listOf("list", "pause", "remove", "create")
                                Tolerance.Full -> true
                            }
                            assertEquals(runs, verdict is Verdict.Run, "$tolerance $action")
                        }
                    }
                    val policy = ApprovalPolicy(agent, home.trustRules)
                    val create = assertIs<Verdict.Ask>(policy.decide(tool, args("action" to "create").toString()))
                    policy.trust(tool, create.trustKeys)
                    assertIs<Verdict.Run>(policy.decide(tool, args("action" to "create").toString()))
                    for (action in listOf("update", "resume", "run")) {
                        assertTrue(assertIs<Verdict.Ask>(policy.decide(tool, args("action" to action).toString())).trustKeys.isEmpty())
                    }
                }
            }
        }

        test("runs can only list or remove themselves", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val r = routines.create(agent, "Watch", "Check", Trigger.Every(5))
                    val other = routines.create(agent, "Other", "Check", Trigger.Every(5))
                    val tool = ScheduleTool(agent, routines, { zone }, routine = r, clock = { now })
                    assertTrue(tool.execute(args("action" to "list")).contains("Watch"))
                    assertFailsWith<IllegalStateException> { tool.execute(args("action" to "create", "name" to "x", "prompt" to "y", "every" to "5m")) }
                    assertFailsWith<IllegalStateException> { tool.execute(args("action" to "remove", "id" to other.id)) }
                    tool.execute(args("action" to "remove"))
                    assertNull(routines.get(agent, r.id))
                }
            }
        }

        test("instances sharing a repository dont lose changes", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val other = Routines(home.routineRepository, home.docs, defaultZone = { zone }, clock = { now }, random = Random(0))
                    routines.create(agent, "A", "p", Trigger.Every(60))
                    other.create(agent, "B", "p", Trigger.Every(60))
                    assertEquals(setOf("Heartbeat", "A", "B"), routines.list(agent).map { it.name }.toSet())
                }
            }
        }
    }
}
