package kinuvo.server.storage

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlin.test.*

val SubmissionReceiptTest by testSuite(testConfig = TestConfig.testScope(true)) {
    for (external in listOf(false, true)) test("settlement rolls the ${if (external) "checkpoint" else "input"} inbox and consumption link back together") {
        testScope.inMemoryDatabase().use { database ->
            val agent = AgentId("a")
            val session = SessionId("s")
            val receipt = SubmissionReceipt("s", "submission", "hash", "queued", true, 1)
            val consumed = SubmissionConsumption("restored-run", "attempt", SubmissionOutcome.Consumed)
            database.submissions.put(receipt)
            database.inbox.put(agent, session, "queued")
            suspend fun settle(crash: Boolean) = database.transaction {
                if (external) database.executionBindings.put(agent, session, "checkpoint")
                else database.sessions.append(agent, session, listOf(SessionEntry.RunStarted("restored-run", "user", "builtin"), SessionEntry.UserMessage("input", submissionId = "queued")))
                database.inbox.delete(session)
                database.submissions.settle("s", "queued", consumed)
                if (crash) error("crash before commit")
            }
            assertFailsWith<IllegalStateException> { settle(true) }
            assertEquals("queued", database.inbox.all().single().body)
            assertTrue(database.sessions.entries(session).isEmpty())
            assertTrue(database.executionBindings.all().isEmpty())
            assertEquals(receipt, database.submissions.get("s", "submission", 1))
            settle(false)
            assertTrue(database.inbox.all().isEmpty())
            if (external) assertEquals("checkpoint", database.executionBindings.all().single().body)
            else assertEquals(2, database.sessions.entries(session).size)
            assertEquals(consumed, database.submissions.get("s", "submission", 1)?.consumption)
        }
    }

    test("settling an evicted queue identity cannot recreate it or alter its replacement") {
        testScope.inMemoryDatabase().use { database ->
            val old = SubmissionReceipt("s", "reused", "old", "old-queue", true, 1)
            database.submissions.put(old)
            repeat(SUBMISSION_RECEIPT_LIMIT) { index -> database.submissions.put(SubmissionReceipt("s", "$index", "hash", "queue-$index", true, 1)) }
            assertNull(database.submissions.get("s", "reused", 1))
            database.submissions.settle("s", "old-queue", SubmissionConsumption("old-run", "old-attempt", SubmissionOutcome.Consumed))
            assertNull(database.submissions.get("s", "reused", 1))
            val replacement = old.copy(inputHash = "new", runId = "new-queue")
            database.submissions.put(replacement)
            database.submissions.settle("s", "old-queue", SubmissionConsumption(null, null, SubmissionOutcome.Cancelled))
            assertEquals(replacement, database.submissions.get("s", "reused", 1))
        }
    }

    test("terminal queue outcomes retain the admission and do not extend retention") {
        testScope.inMemoryDatabase().use { database ->
            for (outcome in SubmissionOutcome.entries) {
                val receipt = SubmissionReceipt("s", outcome.name, "hash", "queue-$outcome", true, 1)
                val consumption = SubmissionConsumption("run", "attempt", outcome)
                database.submissions.put(receipt)
                database.submissions.settle("s", receipt.runId, consumption)
                assertEquals(receipt.copy(consumption = consumption), database.submissions.get("s", outcome.name, 1))
                assertNull(database.submissions.get("s", outcome.name, 1 + SUBMISSION_RECEIPT_RETENTION_MILLIS))
            }
        }
    }
}
