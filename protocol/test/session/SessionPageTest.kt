package kinuvo.protocol.session

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.builtins.ListSerializer

private fun session(id: Int, title: String = "s$id", favorite: Boolean = false) = SessionInfo(SessionId("s$id"), AgentId("a"), title, favorite = favorite)

val SessionPageTest by testSuite {
    test("a diff turns one page into the next") {
        val random = Random(7)
        repeat(500) {
            fun page() = List(random.nextInt(6)) { session(random.nextInt(8), title = "t${random.nextInt(2)}") }.distinctBy { it.id }
                .let { SessionPage(it, random.nextBoolean(), it.filter { random.nextBoolean() }, random.nextInt(3)) }
            val before = page()
            val after = page()
            val changes = before.diff(after)
            if (before == after) assertNull(changes)
            else assertEquals(after, before.apply(ProtocolJson.decodeFromString(ListSerializer(SessionPageChange.serializer()),
                ProtocolJson.encodeToString(ListSerializer(SessionPageChange.serializer()), changes!!))))
        }
    }

    test("a Session leaving the page is removed, and favorites and aggregates follow") {
        val page = SessionPage(listOf(session(2), session(1)), hasMore = false, settledCount = 1)
        val next = SessionPage(listOf(session(1, favorite = true)), hasMore = false, favorites = listOf(session(1, favorite = true)), settledCount = 0)
        val changes = page.diff(next)!!
        assertEquals(SessionPageChange.Remove(SessionId("s2")), changes.first())
        assertEquals(next, page.apply(changes))
    }
}
