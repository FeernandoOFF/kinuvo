package kinuvo.plugins.todoist

import kinuvo.testing.fixedSources
import kinuvo.plugins.todoist.TodoistTestFixture.Companion.TASK

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.plugin.instance
import kinuvo.server.plugin.ProviderTask
import kinuvo.server.plugin.TaskChange
import kinuvo.server.plugin.TaskList
import kinuvo.server.plugin.TaskApp
import kotlinx.datetime.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private class TodoistTestFixture {
    val requests = mutableListOf<String>()
    var status = HttpStatusCode.OK
    val http = HttpClient(MockEngine { req ->
        val body = (req.body as? TextContent)?.text
        requests += "${req.method.value} ${req.url.encodedPath}?${req.url.encodedQuery} ${req.headers[HttpHeaders.Authorization]}" + (body?.let { " $it" } ?: "")
        val json = when (req.url.encodedPath) {
            "/api/v1/projects" -> """{"results":[{"id":"p1","name":"Inbox"}],"next_cursor":null}"""
            "/api/v1/tasks" -> if (req.method.value == "POST") TASK
                else if (req.url.parameters["cursor"] == null) """{"results":[$TASK],"next_cursor":"c2"}"""
                else """{"results":[{"id":"t2","project_id":"p1","content":"Second","description":"","due":null,"checked":false}],"next_cursor":null}"""
            "/api/v1/tasks/completed/by_completion_date" -> """{"items":[{"id":"t3","project_id":"p1","content":"Old","checked":true}],"next_cursor":null}"""
            "/api/v1/tasks/t1" -> TASK
            "/api/v1/tasks/t1/close" -> ""
            else -> null
        }
        if (json == null) respond("", HttpStatusCode.NotFound)
        else respond(json, status, headersOf(HttpHeaders.ContentType, "application/json"))
    })
    val hosts = PluginHosts(http) { _, value -> if (value == "\${op://Kinuvo/Todoist/token}") "secret-token" else value }

     fun close() { hosts.close(); http.close() }

    fun todoist(options: Map<String, String> = mapOf("token" to "\${op://Kinuvo/Todoist/token}")): TaskApp {
        val plugin = TodoistPlugin(fixedSources())
        val provider = plugin.taskProviders.single()
        provider.checkOptions(options)
        val grants = provider.grants(plugin.instance, options)
        return provider.configured(provider.effectiveOptions(options), hosts.bind(plugin.manifest, plugin.instance) { grants })
    }

    companion object {
        const val TASK = """{"id":"t1","project_id":"p1","content":"Buy milk","description":"2%","due":{"date":"2026-11-05","is_recurring":false},"checked":false}"""
    }
}

val TodoistTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TodoistTestFixture() } closeWith { close() } asContextForEach {
        test("reads projects and every page of tasks", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val todoist = todoist()
                    assertEquals(listOf(TaskList("p1", "Inbox")), todoist.lists())
                    assertEquals(listOf(ProviderTask("t1", "p1", "Buy milk", "2%", LocalDate(2026, 11, 5)), ProviderTask("t2", "p1", "Second")), todoist.tasks("p1"))
                    assertEquals(listOf("t1", "t2", "t3"), todoist.tasks("p1", includeDone = true).map { it.id })
                    assertEquals("GET /api/v1/projects?limit=200 Bearer secret-token", requests.first())
                }
            }
        }

        test("creates and updates tasks", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val todoist = todoist()
                    todoist.create("p1", "Buy milk", "2%", LocalDate(2026, 11, 5))
                    assertEquals("""POST /api/v1/tasks? Bearer secret-token {"content":"Buy milk","description":"2%","project_id":"p1","due_date":"2026-11-05"}""", requests.last())
                    requests.clear()
                    todoist.update("t1", TaskChange(title = "Buy oat milk", clearDue = true, done = true))
                    assertEquals(listOf(
                        """POST /api/v1/tasks/t1? Bearer secret-token {"content":"Buy oat milk","due_string":"no date"}""",
                        "POST /api/v1/tasks/t1/close? Bearer secret-token",
                        "GET /api/v1/tasks/t1? Bearer secret-token",
                    ), requests)
                    assertNull(todoist.task("missing"))
                }
            }
        }

        test("explains a refused token", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    status = HttpStatusCode.Unauthorized
                    assertEquals("Todoist refused the API token (HTTP 401)", assertFailsWith<IllegalStateException> { todoist().lists() }.message)
                    assertFailsWith<IllegalArgumentException> { todoist(emptyMap()) }
                }
            }
        }
    }
}
