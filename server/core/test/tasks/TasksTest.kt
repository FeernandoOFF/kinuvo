package kinuvo.server.tasks

import de.infix.testBalloon.framework.core.testSuite
import arrow.core.left
import kinuvo.protocol.board.TaskError
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.agent.AgentId
import kinuvo.server.plugin.TaskProvider
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.server.plugin.Tool
import kinuvo.server.Policy
import kinuvo.server.Tolerance
import kinuvo.server.Verdict
import kinuvo.protocol.execution.PolicyCeiling
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertIs
import kinuvo.server.TestHome
import kinuvo.server.store.FileBoard
import kinuvo.server.store.LocalTaskApp
import kinuvo.protocol.board.TaskStatus
import kinuvo.protocol.session.SessionId
import kotlinx.datetime.LocalDate
import kotlinx.io.files.Path
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class TasksTestFixture {
    val home = TestHome()
    val provider = LocalTaskApp(Path(home.files.home, "tasks.json"))
    var config = TasksConfig(lists = mapOf("Inbox" to "default"))
    val tasks = Tasks(listOf(TaskProvider.of("local", "Kinuvo", provider)), FileBoard(Path(home.files.home, "board.json")), { config }, { setOf("default", "travel") }, { LocalDate(2026, 10, 1) })
}

val TasksTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TasksTestFixture() } asContextForEach {
        for ((name, args) in mapOf(
            "explicit assignment" to """{"action":"create","title":"Explicit","assignee":"travel"}""",
            "list default assignment" to """{"action":"create","title":"Default"}""",
            "mention assignment" to """{"action":"create","title":"Mention","notes":"Ask @travel"}""",
            "reopen" to """{"action":"update","status":"todo"}""",
            "update assignment" to """{"action":"update","assignee":"travel"}""",
            "update mention" to """{"action":"update","title":"Ask @travel"}""",
        )) {
            test("Session ceiling refuses Task $name") {
                with(it) {
                    if (name == "update mention") config = TasksConfig(lists = mapOf("Inbox" to ""))
                    val existing = tasks.createOrThrow("Existing", assignee = if (name == "update mention") null else AgentId(""))
                    if (name == "reopen") tasks.updateOrThrow(existing.id, assignee = AgentId("travel"), status = TaskStatus.Done)
                    val before = tasks.all(includeDone = true)
                    val tool = object : Tool by TasksTool(tasks, home.agent) {
                        override val identity = ToolIdentity(PluginInstanceId("kinuvo.tasks"), "tasks")
                    }
                    val json = JsonObject(Json.parseToJsonElement(args).jsonObject + ("id" to JsonPrimitive(existing.id)))
                    // Without a ceiling this mutation really produces a dispatchable Task.
                    assertIs<Verdict.Run>(Policy(home.agent, home.trustRules, Tolerance.Full).decide(tool, json.toString()))
                    val policy = Policy(home.agent, home.trustRules, Tolerance.Full, ceiling = PolicyCeiling(tolerance = "full"))
                    assertIs<Verdict.Block>(policy.decide(tool, json.toString()))
                    assertEquals(before, tasks.all(includeDone = true))
                    assertIs<Verdict.Run>(policy.decide(tool, """{"action":"list"}"""))
                    tool.execute(json)
                    assertTrue(tasks.ready().isNotEmpty())
                }
            }
        }

        test("assignee comes from board then mention then list", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val byList = tasks.createOrThrow("Buy milk")
                    assertEquals(AgentId("default"), byList.assignee)
                    assertEquals(AgentId("travel"), tasks.createOrThrow("Renew passport @travel").assignee)
                    assertEquals(AgentId("default"), tasks.createOrThrow("Email @someone").assignee)
                    assertEquals(AgentId("travel"), tasks.updateOrThrow(byList.id, assignee = AgentId("travel")).assignee)
                    assertNull(tasks.updateOrThrow(byList.id, assignee = AgentId("")).assignee)
                    assertEquals(TaskError.NoAgent("nobody").left(), tasks.tryUpdate(byList.id, assignee = AgentId("nobody")).map { })
                    assertEquals(TaskError.NoAgent("nobody").left(), tasks.tryCreate("Ghost's", assignee = AgentId("nobody")).map { })
                    assertNull(tasks.createOrThrow("Mine, not @travel-desk's", assignee = AgentId("")).assignee)
                    assertEquals(AgentId("default"), tasks.createOrThrow("Ask @travel-desk").assignee)
                }
            }
        }

        test("stuck tasks wait after a restart", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val t = tasks.createOrThrow("Renew passport")
                    tasks.claim(t.id)
                    tasks.reconcile { false }
                    assertEquals(TaskStatus.Waiting, tasks.getOrThrow(t.id).status)
                }
            }
        }

        test("ready tasks are assigned todo and within the window", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val soon = tasks.createOrThrow("Soon", due = LocalDate(2026, 10, 3))
                    tasks.createOrThrow("Later", due = LocalDate(2026, 10, 20))
                    val undated = tasks.createOrThrow("Whenever")
                    tasks.updateOrThrow(tasks.createOrThrow("Nobody's").id, assignee = AgentId(""))
                    assertEquals(setOf(soon.id, undated.id), tasks.ready().map { it.id }.toSet())
                }
            }
        }

        test("blank tasks are left out", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val list = provider.lists().first().id
                    provider.create(list, " ", "", null)
                    val kept = tasks.createOrThrow("Buy milk")
                    assertEquals(listOf(kept.id), tasks.all().map { it.id })
                    assertEquals(listOf(kept.id), tasks.ready().map { it.id })
                }
            }
        }

        test("runs move tasks along and done is the providers", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val t = tasks.createOrThrow("Renew passport")
                    assertTrue(tasks.claim(t.id))
                    assertFalse(tasks.claim(t.id))
                    tasks.started(t.id, SessionId("s1"))
                    assertEquals(TaskStatus.InProgress, tasks.getOrThrow(t.id).status)
                    assertTrue(tasks.ready().none { it.id == t.id })
                    tasks.finished(t.id)
                    assertEquals(TaskStatus.Waiting, tasks.getOrThrow(t.id).status)

                    assertFalse(provider.tasks("inbox", includeDone = true).single().done)
                    tasks.appendReply(t.id, "Kinuvo", "Form drafted")
                    assertEquals("Kinuvo: Form drafted", tasks.getOrThrow(t.id).notes)
                    assertEquals(TaskStatus.Done, tasks.updateOrThrow(t.id, status = TaskStatus.Done).status)
                    assertTrue(provider.tasks("inbox", includeDone = true).single().done)
                    assertTrue(tasks.all().isEmpty())
                    assertEquals(TaskStatus.Todo, tasks.updateOrThrow(t.id, status = TaskStatus.Todo).status)
                    assertEquals(listOf(SessionId("s1")), tasks.getOrThrow(t.id).sessionIds)
                }
            }
        }

        test("tool lists creates and updates", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = TasksTool(tasks, home.agent)
                    tool.execute(buildJsonObject { put("action", "create"); put("title", "Book flights"); put("due", "2026-10-05"); put("assignee", "travel") })
                    val id = tasks.all().single().id
                    assertTrue("Book flights" in tool.execute(buildJsonObject { put("action", "list") }))
                    assertEquals("No open tasks.", tool.execute(buildJsonObject { put("action", "list"); put("mine", "true") }))
                    tool.execute(buildJsonObject { put("action", "update"); put("id", id); put("status", "waiting"); put("due", "none"); put("assignee", "none") })
                    assertEquals(TaskStatus.Waiting, tasks.getOrThrow(id).status)
                    assertNull(tasks.getOrThrow(id).due)
                    assertNull(tasks.getOrThrow(id).assignee)
                    assertFailsWith<IllegalArgumentException> { tool.execute(buildJsonObject { put("action", "create"); put("title", "x"); put("due", "soon") }) }
                }
            }
        }

        test("assigned run can finish only its own task", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val assigned = tasks.createOrThrow("Assigned")
                    val other = tasks.createOrThrow("Other")
                    val tool = TasksTool(tasks, home.agent, assigned.id)
                    assertFalse("Other" in tool.execute(buildJsonObject { put("action", "list") }))
                    assertFailsWith<IllegalArgumentException> {
                        tool.execute(buildJsonObject { put("action", "update"); put("id", other.id); put("status", "done") })
                    }
                    assertFailsWith<IllegalArgumentException> {
                        tool.execute(buildJsonObject { put("action", "create"); put("title", "New") })
                    }
                    assertFailsWith<IllegalArgumentException> {
                        tool.execute(buildJsonObject { put("action", "comment"); put("id", assigned.id); put("text", "Progress") })
                    }
                    assertEquals("", tasks.getOrThrow(assigned.id).notes)
                    tool.execute(buildJsonObject { put("action", "update"); put("id", assigned.id); put("status", "done") })
                    assertEquals(TaskStatus.Done, tasks.getOrThrow(assigned.id).status)
                    assertEquals(TaskStatus.Todo, tasks.getOrThrow(other.id).status)
                }
            }
        }
    }
}
