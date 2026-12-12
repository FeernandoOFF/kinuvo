package kinuvo.ui.e2e

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.board.TaskOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.Api
import kinuvo.protocol.board.TaskError
import kinuvo.protocol.board.TaskInfo
import kinuvo.protocol.board.TaskStatus
import kinuvo.server.throwing
import kinuvo.protocol.knowledge.KnowledgeOperations
import kotlin.test.assertEquals

val HomeFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("board creates a task and shows live updates") {
        appTest("board", scenario = {
            task("Plan mobile tests")
            task("Completed fixture task", status = TaskStatus.Done)
        }) {
            pair()
            openHome()
            tap("Board")
            await("Plan mobile tests")
            assertScreenshot("board")
            tap("New task")
            tap("Renew passport")
            type("New mobile task")
            tap("Add task")
            await("New mobile task")
            val created = server.harness.tasks.all().single { it.title == "New mobile task" }
            throwing<TaskError, TaskInfo> { server.harness.tasks.update(created.id, title = "Task updated by server") }
            await("Task updated by server")
            gone("New mobile task")
            repeat(6) { if (!visible("Completed fixture task")) swipe(60, 60, 10, 60) }
            await("Completed fixture task")
            screenshot("board-done")
            requestsAtLeast(TaskOperations.Lists)
            requestsAtLeast(TaskOperations.List)
            requests(TaskOperations.Create, 1)
            assertEquals(listOf("New mobile task"), server.spy.params(TaskOperations.Create).map { it.title })
        }
    }

    test("board in dark mode") {
        appTest("board-dark", dark = true, scenario = { task("Plan mobile tests") }) {
            pair()
            openHome()
            tap("Board")
            await("Plan mobile tests")
            assertScreenshot("board")
        }
    }

    test("knowledge searches and follows links") {
        appTest("knowledge", scenario = {
            note("human", "Fernando", "Maintains Kinuvo and Mockstro.")
            note("project", "Kinuvo project", "Testing mobile workflows with [[Fernando]].")
        }) {
            pair()
            openHome()
            tap("Knowledge")
            assertScreenshot("knowledge")
            tap("Search people, projects, places…")
            type("Missing")
            requestsAtLeast(KnowledgeOperations.Search)
            await("No matches.")
            clear()
            type("Kinuvo")
            requestsAtLeast(KnowledgeOperations.Search, 2)
            await("Kinuvo project")
            screenshot("knowledge-search")
            tap("Kinuvo project")
            await("Linked notes")
            screenshot("knowledge-note")
            tap("Fernando")
            await("Maintains Kinuvo and Mockstro.")
            tap("Back")
            await("Kinuvo project")
            requestsAtLeast(KnowledgeOperations.Changes)
            requestsAtLeast(KnowledgeOperations.Search, 2)
            requests(KnowledgeOperations.GetNote, 2)
            assertEquals(setOf("Missing", "Kinuvo"), server.spy.params(KnowledgeOperations.Search).map { it.query }.toSet())
        }
    }
}
