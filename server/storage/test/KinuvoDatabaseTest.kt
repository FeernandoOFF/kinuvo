package kinuvo.server.storage

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** An empty in-memory database whose queries run on this test's virtual-time dispatcher. */
fun TestScope.inMemoryDatabase() = KinuvoDatabase.inMemory(StandardTestDispatcher(testScheduler))

val KinuvoDatabaseTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("the Session log keeps per-Session positions and a Server-wide order") {
        testScope.inMemoryDatabase().use { database ->
            val log = database.room.sessionLog()
            fun row(session: String, seq: Long) = SessionLogRow(sessionId = session, seq = seq, entryId = "$session-$seq", type = "message", runId = null, body = "{}")
            val first = log.append(row("a", 0))
            val second = log.append(row("b", 0))
            val third = log.append(row("a", 1))
            assertEquals(listOf(first, second, third), listOf(first, second, third).sorted())
            assertEquals(listOf(0L, 1L), log.entries("a").map { it.seq })
            assertEquals(listOf(1L), log.entries("a", after = 0).map { it.seq })
            assertFailsWith<Exception> { log.append(row("a", 1).copy(entryId = "other")) }
        }
    }
}
