package kinuvo.server.store

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.builtin.activeHistory
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.session.taskPrompt
import kinuvo.protocol.session.withWrittenAt
import kinuvo.server.TestHome
import kinuvo.sources.clockOf
import kinuvo.testing.fixedSources
import kinuvo.server.plugin.exists
import kinuvo.server.inMemoryDatabase
import kinuvo.server.storage.SessionCommitConflict
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

val RoomSessionsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("write times survive reload and replay") {
        with(testScope) {
            var now = 100L
            val sessions = RoomSessions(inMemoryDatabase(Path("unused")), fixedSources().copy(clock = clockOf { now }))
            val agent = AgentId("main")
            val session = sessions.createSession(agent, "instructions")
            val reply = SessionEntry.AssistantMessage("reply", "reply")
            now = 200L
            assertEquals(200L, sessions.appendAll(agent, session.id, listOf(reply)).single().writtenAt)
            now = 300L
            assertEquals(emptyList(), sessions.appendAll(agent, session.id, listOf(reply.copy(writtenAt = 999L))))
            assertEquals(listOf(100L, 200L), sessions.entries(agent, session.id).map { it.writtenAt })
        }
    }

    test("external batch is atomic idempotent and keeps concurrent details") {
        with(testScope) {
            val home = TestHome()
            val store = home.store
            val session = store.createSession(AgentId("external"), "")
            assertEquals(false, home.files.config(AgentId("external")).exists())
            assertEquals(listOf(home.agent.id), store.agents().map { it.id })
            val user = SessionEntry.UserMessage("same", submissionId = "submission")
            val reply = SessionEntry.AssistantMessage("reply", messageId = "reply")
            val call = SessionEntry.ToolCall(ToolCallId("tool"), "read", "{}")
            val result = SessionEntry.ToolResult(ToolCallId("tool"), "read", "done")
            store.append(AgentId("external"), session.id, user)
            val details = SessionEntry.Details("Renamed", true)
            store.append(AgentId("external"), session.id, details)
            val batch = listOf(user, call, result, reply)
            assertEquals(listOf(call, result, reply), store.appendAll(AgentId("external"), session.id, batch).map { it.withWrittenAt(null) })
            assertEquals(emptyList(), store.appendAll(AgentId("external"), session.id, batch).map { it.withWrittenAt(null) })
            val saved = store.entries(AgentId("external"), session.id)
            assertEquals(listOf(SessionEntry.Started(""), user, details, call, result, reply), saved.map { it.withWrittenAt(null) })
            assertFailsWith<SessionCommitConflict> {
                store.appendAll(AgentId("external"), session.id, listOf(SessionEntry.Notice("new", "gap", "gap"), reply.copy(text = "changed")))
            }
            assertEquals(saved, store.entries(AgentId("external"), session.id))
            val notice = SessionEntry.Notice("notice", "gap", "Missing history", draft = listOf(reply))
            store.appendAll(AgentId("external"), session.id, listOf(notice))
            assertEquals(listOf(user, call, result, reply), store.entries(AgentId("external"), session.id).activeHistory().map { it.withWrittenAt(null) })
            assertEquals("Renamed", store.session(AgentId("external"), session.id).title)
            assertFailsWith<IllegalArgumentException> { store.entries(home.agent.id, session.id) }
        }
    }

    test("entries from a newer Server survive discards") {
        with(testScope) {
            val home = TestHome()
            val store = home.store
            val session = store.createSession(home.agent.id, "")
            val future = Json.parseToJsonElement("""{"type":"future_entry","runId":"r","nested":{"a":[1]},"writtenAt":5}""") as JsonObject
            store.append(home.agent.id, session.id, SessionEntry.Unknown(future))
            store.appendAll(home.agent.id, session.id, listOf(SessionEntry.AssistantMessage("reply", "reply")))
            store.tombstone(home.agent.id, session.id, setOf(2), at = 9)
            val entries = store.entries(home.agent.id, session.id)
            assertEquals(SessionEntry.Unknown(future), entries[1])
            assertEquals(SessionEntry.Discarded(9), entries.last())
        }
    }

    test("every session path rejects unsafe owners and ids") {
        with(testScope) {
            val store = TestHome().store
            assertFailsWith<IllegalArgumentException> { store.sessions(AgentId("../outside")) }
            assertFailsWith<IllegalArgumentException> { store.createSession(AgentId("../outside"), "") }
            assertFailsWith<IllegalArgumentException> { store.session(AgentId("../outside"), SessionId("safe")) }
            assertFailsWith<IllegalArgumentException> { store.appendAll(AgentId("../outside"), SessionId("safe"), emptyList()) }
            assertFailsWith<IllegalArgumentException> { store.deleteSession(AgentId("../outside"), SessionId("safe")) }
            assertFailsWith<IllegalArgumentException> { store.tombstone(AgentId("safe"), SessionId("../outside"), setOf(0), 1) }
            assertFailsWith<IllegalArgumentException> { store.entries(AgentId("safe"), SessionId("../outside")) }
            assertFailsWith<IllegalArgumentException> { store.append(AgentId("safe"), SessionId("../outside"), SessionEntry.UserMessage("unsafe")) }
        }
    }

    test("uuid legacy ids have no fabricated date") {
        with(testScope) {
            val home = TestHome()
            val id = "b55ae592-d468-49ad-ac8b-14a79c1db576"
            home.store.append(AgentId("external"), SessionId(id), SessionEntry.Started(""))
            assertNull(home.store.session(AgentId("external"), SessionId(id)).createdAt)
            assertEquals(0L, home.store.sessions(AgentId("external")).single().legacyOrder)
        }
    }

    test("new session never reuses an id taken by another agent") {
        with(testScope) {
            val home = TestHome()
            val other = home.store.createAgent("other")
            val suffixes = ArrayDeque(listOf(0x1234, 0x1234, 0x5678, 0x5678, 0x9abc))
            val random = object : Random() {
                override fun nextBits(bitCount: Int) = 0
                override fun nextInt(from: Int, until: Int) = suffixes.removeFirst()
            }
            val store = RoomSessions(inMemoryDatabase(Path("unused")), fixedSources().copy(random = random, clock = clockOf { 1_700_000_000_000L }))
            val first = store.createSession(other.id, "instructions")
            val second = store.createSession(home.agent.id, "instructions")
            val third = store.createSession(home.agent.id, "instructions")
            assertTrue(first.id.value.endsWith("-1234"))
            assertEquals(first.id.value.dropLast(4) + "5678", second.id.value)
            assertEquals(first.id.value.dropLast(4) + "9abc", third.id.value)
            assertEquals(setOf(second.id, third.id), store.sessions(home.agent.id).map { it.id }.toSet())
            assertEquals(listOf(first.id), store.sessions(other.id).map { it.id })
        }
    }

    test("concurrent creates that draw the same id get different Sessions") {
        with(testScope) {
            val home = TestHome()
            val database = inMemoryDatabase(Path("unused"))
            fun sessions() = RoomSessions(database, fixedSources().copy(random = object : Random() {
                val suffixes = ArrayDeque(listOf(0x1234, 0x5678))
                override fun nextBits(bitCount: Int) = 0
                override fun nextInt(from: Int, until: Int) = suffixes.removeFirst()
            }, clock = clockOf { 1_700_000_000_000L }))
            val created = listOf(sessions(), sessions()).map { async { it.createSession(home.agent.id, "instructions") } }.awaitAll()
            assertEquals(2, created.map { it.id }.toSet().size)
            created.forEach { assertEquals(1, sessions().entries(home.agent.id, it.id).size) }
        }
    }

    test("routine session joins the chats once it reports or the user joins in") {
        with(testScope) {
            val home = TestHome()
            val routine = RoutineRef("watch", "Watch")
            val quiet = home.store.createSession(home.agent.id, "instructions", routine)
            home.store.append(home.agent.id, quiet.id, SessionEntry.Outcome(report = false))
            assertEquals(false, home.store.session(home.agent.id, quiet.id).inChats)
            home.store.append(home.agent.id, quiet.id, SessionEntry.UserMessage("what changed?"))
            assertEquals(true, home.store.session(home.agent.id, quiet.id).inChats)
            val reported = home.store.createSession(home.agent.id, "instructions", routine)
            home.store.append(home.agent.id, reported.id, SessionEntry.UserMessage("Check", routine))
            assertEquals(false, home.store.session(home.agent.id, reported.id).inChats)
            home.store.append(home.agent.id, reported.id, SessionEntry.Outcome(report = true, summary = "Something changed"))
            assertEquals(true, home.store.session(home.agent.id, reported.id).inChats)
            home.store.tombstone(home.agent.id, reported.id, setOf(2, 3), at = 1)
            assertEquals(false, home.store.session(home.agent.id, reported.id).inChats)
        }
    }

    test("task run is titled by its task") {
        with(testScope) {
            val home = TestHome()
            val session = home.store.createSession(home.agent.id, "instructions")
            home.store.append(home.agent.id, session.id, SessionEntry.UserMessage(taskPrompt("t1", "Renew passport") + "\nDue: 2026-10-09"))
            val info = home.store.session(home.agent.id, session.id)
            assertEquals("Renew passport", info.title)
            assertEquals("t1", info.task)
        }
    }

    test("round trips session entries and discards without reusing positions") {
        with(testScope) {
            val home = TestHome()
            val store = home.store
            val agent = home.agent
            val session = store.createSession(agent.id, "be nice")
            store.append(agent.id, session.id, SessionEntry.UserMessage("hello there"))
            store.append(agent.id, session.id, SessionEntry.ToolCall(ToolCallId("c1"), "memory", """{"a":1}"""))
            assertEquals(
                listOf(SessionEntry.Started("be nice"), SessionEntry.UserMessage("hello there"), SessionEntry.ToolCall(ToolCallId("c1"), "memory", """{"a":1}""")),
                store.entries(agent.id, session.id).map { it.withWrittenAt(null) },
            )
            assertEquals("hello there", store.sessions(agent.id).single().title)
            store.tombstone(agent.id, session.id, setOf(1, 2), at = 7)
            assertEquals(listOf(SessionEntry.Started("be nice"), SessionEntry.Discarded(7), SessionEntry.Discarded(7)), store.entries(agent.id, session.id).map { if (it is SessionEntry.Started) it.withWrittenAt(null) else it })
            assertEquals(3, store.entryCount(agent.id, session.id))
            store.append(agent.id, session.id, SessionEntry.UserMessage("again"))
            assertEquals(4, store.entryCount(agent.id, session.id))
            assertEquals("again", store.session(agent.id, session.id).title)
        }
    }

    test("summaries follow every write path and equal a fresh read") {
        with(testScope) {
            val home = TestHome()
            val store = home.store
            val agent = home.agent.id
            val first = store.createSession(agent, "").id
            val second = store.createSession(agent, "").id
            suspend fun assertSummariesMatchLog() {
                val reopened = home.reopenedStore()
                assertEquals(reopened.sessions(agent), store.sessions(agent))
                for (id in listOf(first, second)) assertEquals(store.entries(agent, id).size, store.entryCount(agent, id))
            }
            assertSummariesMatchLog()
            store.append(agent, first, SessionEntry.UserMessage("Hello there"))
            store.append(agent, first, SessionEntry.Settings(SessionSettings(model = "m")))
            store.append(agent, first, SessionEntry.Details("Named", true))
            store.appendAll(agent, second, listOf(SessionEntry.UserMessage("Other", submissionId = "s"), SessionEntry.AssistantMessage("r", "r")))
            assertSummariesMatchLog()
            store.tombstone(agent, first, setOf(1), at = 1)
            assertEquals("Named", store.session(agent, first).title)
            assertSummariesMatchLog()
            store.deleteSession(agent, second)
            assertEquals(listOf(first), store.sessions(agent).map { it.id })
            assertEquals(0, store.entryCount(agent, second))
        }
    }

    test("another agents session fails") {
        with(testScope) {
            val home = TestHome()
            val store = home.store
            val other = store.createAgent("other")
            val id = store.createSession(home.agent.id, "").id
            assertFailsWith<IllegalArgumentException> { store.entryCount(other.id, id) }
            assertFailsWith<IllegalArgumentException> { store.append(other.id, id, SessionEntry.UserMessage("x")) }
            assertFailsWith<IllegalArgumentException> { store.deleteSession(other.id, id) }
            assertEquals(1, store.entryCount(home.agent.id, id))
        }
    }
}
