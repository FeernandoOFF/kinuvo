@file:RealTime

package kinuvo.server.storage

import androidx.room.useReaderConnection
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.testing.RealTime
import kotlinx.coroutines.Dispatchers
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Real files and threads: WAL and closing need the disk database. */
@OptIn(ExperimentalPathApi::class)
val DiskDatabaseTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a disk database runs in WAL mode and refuses queries after closing") {
        val directory = Files.createTempDirectory("kinuvo-database")
        try {
            val database = KinuvoDatabase.open(directory.resolve(KinuvoDatabase.FILE_NAME).toString(), Dispatchers.IO)
            database.use {
                val mode = it.room.useReaderConnection { connection -> connection.usePrepared("PRAGMA journal_mode") { s -> s.step(); s.getText(0) } }
                assertEquals("wal", mode)
            }
            assertFailsWith<Exception> { database.room.sessionLog().entries("a") }
        } finally {
            directory.deleteRecursively()
        }
    }

    test("projections survive a restart and still equal a rebuild from the log") {
        val directory = Files.createTempDirectory("kinuvo-database")
        try {
            val file = directory.resolve(KinuvoDatabase.FILE_NAME).toString()
            val agent = AgentId("main")
            val session = SessionId("s1")
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                database.sessions.append(agent, session, listOf(SessionEntry.UserMessage("first", writtenAt = 1), SessionEntry.AssistantMessage("answer", "a1", writtenAt = 1), SessionEntry.UserMessage("second", writtenAt = 1)))
                database.sessions.discard(agent, session, setOf(0, 1), at = 5)
            }
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                database.sessions.append(agent, session, listOf(SessionEntry.Details("Named", writtenAt = 2)))
                val summary = database.sessions.summary(session)!!.projection
                assertEquals(database.sessions.rebuilt(session), summary)
                assertEquals("second", summary.title)
                assertEquals(listOf(SessionEntry.Discarded(5), SessionEntry.Discarded(5)), database.sessions.entries(session).take(2))
            }
        } finally {
            directory.deleteRecursively()
        }
    }
    test("submission receipts survive closing independently of transcript rewrites") {
        val directory = Files.createTempDirectory("kinuvo-receipt-database")
        try {
            val file = directory.resolve(KinuvoDatabase.FILE_NAME).toString()
            val agent = AgentId("main")
            val session = SessionId("s1")
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                database.sessions.append(agent, session, listOf(SessionEntry.UserMessage("private text", writtenAt = 1)))
                database.submissions.put(SubmissionReceipt(session.value, "submission", "hash", "run", true, 1))
                database.sessions.discard(agent, session, setOf(0), at = 2)
            }
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                val receipt = requireNotNull(database.submissions.get(session.value, "submission", 3))
                assertEquals("hash", receipt.inputHash)
                assertEquals("run", receipt.runId)
                assertEquals(true, receipt.queued)
                database.sessions.delete(agent, session)
                assertEquals(null, database.submissions.get(session.value, "submission", 3))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    test("execution grants and Session ownership survive reopening") {
        val directory = Files.createTempDirectory("kinuvo-grant-database")
        try {
            val file = directory.resolve(KinuvoDatabase.FILE_NAME).toString()
            val agent = AgentId("a")
            val session = SessionId("s")
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                database.executionGrants.grant(ExecutionGrantRecord("identity", "friend", "hash", setOf(agent), 100, "phone"))
                database.transaction {
                    database.sessions.create(agent, session, listOf(SessionEntry.Started("", writtenAt = 1)))
                    database.executionGrants.claim("hash", agent, session, 1)
                }
            }
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                val grant = database.executionGrants.all().single()
                assertEquals("identity", grant.identity)
                assertEquals("phone", grant.phone)
                assertEquals(100L, grant.expiresAt)
                assertTrue(database.executionGrants.owns("hash", agent, session, 99))
                assertEquals(false, database.executionGrants.owns("hash", agent, session, 100))
                assertTrue(database.sessions.summary(session) != null)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    test("receipt cleanup uses expiry and per Session indexes") {
        KinuvoDatabase.inMemory(Dispatchers.IO).use { database ->
            suspend fun plan(sql: String) = database.room.useReaderConnection { connection ->
                connection.usePrepared("EXPLAIN QUERY PLAN $sql") { statement ->
                    buildList { while (statement.step()) add(statement.getText(3)) }
                }
            }
            val expiry = plan("DELETE FROM submission_receipt WHERE written_at <= 1")
            assertTrue(expiry.any { it.contains("USING INDEX index_submission_receipt_written_at") }, expiry.toString())
            val trim = plan("DELETE FROM submission_receipt WHERE session_id = 's' AND position NOT IN (SELECT position FROM submission_receipt WHERE session_id = 's' ORDER BY position DESC LIMIT 256)")
            assertTrue(trim.any { it.contains("index_submission_receipt_session_id_position") }, trim.toString())
            assertTrue(trim.none { it.contains("SCAN submission_receipt") || it.contains("TEMP B-TREE") }, trim.toString())
            database.submissions.put(SubmissionReceipt("s", "id", "hash", "run", false, 1))
            assertEquals(null, database.submissions.get("s", "id", 1 + SUBMISSION_RECEIPT_RETENTION_MILLIS))
            assertEquals(1, database.room.submissionReceipt().get("s", "id")?.writtenAt?.toInt(), "reads leave expiry cleanup to writes")
        }
    }

}
