package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.session.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlin.test.*

private class SessionGroupsTestFixture {
    val daily = RoutineRef("daily", "Daily digest")
    val weekly = RoutineRef("weekly", "Weekly review")
    fun s(id: String, title: String = id, routine: RoutineRef? = null) = SessionInfo(SessionId(id), AgentId("a"), title, routine = routine)
}

val SessionGroupsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SessionGroupsTestFixture() } asContextForEach {
        test("grouping keeps order and folds earlier runs under the latest") {
            with(it) {
                val sessions = listOf(s("d3", routine = daily), s("p1"), s("w2", routine = weekly), s("d2", routine = daily), s("p2"), s("d1", routine = daily), s("w1", routine = weekly))
                val groups = sessions.groupRoutineRuns()
                assertEquals(listOf("d3", "p1", "w2", "p2"), groups.map { it.session.id.value })
                assertEquals(listOf("d2", "d1"), groups[0].earlier.map { it.id.value })
                assertEquals(emptyList(), groups[1].earlier)
                assertEquals(listOf("w1"), groups[2].earlier.map { it.id.value })
                assertEquals(emptyList(), groups[3].earlier)
            }
        }

        test("a single run and an empty list need no folding") {
            with(it) {
                assertEquals(emptyList(), emptyList<SessionInfo>().groupRoutineRuns())
                assertEquals(listOf(SessionGroup(s("d1", routine = daily))), listOf(s("d1", routine = daily)).groupRoutineRuns())
            }
        }

        test("search needs every word ignoring case") {
            with(it) {
                val sessions = listOf(s("1", "Plan the Berlin trip"), s("2", "Berlin budget"), s("3", "Trip to Paris"))
                assertEquals(listOf("1", "2"), sessions.search("berlin").map { it.id.value })
                assertEquals(listOf("1"), sessions.search("TRIP  berlin").map { it.id.value })
                assertEquals(listOf("1", "3"), sessions.search(" trip ").map { it.id.value })
                assertEquals(emptyList(), sessions.search("berlin paris"))
            }
        }

        test("blank search keeps everything") {
            with(it) {
                val sessions = listOf(s("1", "One"), s("2", "Two"))
                assertEquals(sessions, sessions.search(""))
                assertEquals(sessions, sessions.search("   "))
            }
        }
    }
}
