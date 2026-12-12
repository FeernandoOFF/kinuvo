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

/** Ids repeat across Sessions and between a tool call and its result; only (Session, type, id) is unique. */
val KinuvoDatabaseTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("the Session log keeps per-Session positions and a Server-wide order") {
        testScope.inMemoryDatabase().use { database ->
            val log = database.room.sessionLog()
            fun row(session: String, seq: Long, type: String = "tool_call", id: String? = "t$seq") =
                SessionLogRow(sessionId = session, seq = seq, type = type, protocolId = id, runId = null, body = "{}")
            val first = log.append(row("a", 0))
            val second = log.append(row("b", 0))
            val third = log.append(row("a", 1))
            assertEquals(listOf(first, second, third), listOf(first, second, third).sorted())
            assertEquals(listOf(0L, 1L), log.entries("a").map { it.seq })
            assertEquals(listOf(1L), log.entries("a", after = 0).map { it.seq })
            assertFailsWith<Exception> { log.append(row("a", 1, id = "other")) }
            log.append(row("a", 2, type = "tool_result", id = "t0"))
            log.append(row("a", 3, id = null))
            log.append(row("a", 4, id = null))
            assertFailsWith<Exception> { log.append(row("a", 5, id = "t0")) }
        }
    }
}
