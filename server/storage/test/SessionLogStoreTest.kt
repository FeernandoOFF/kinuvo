package kinuvo.server.storage

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.session.withWrittenAt
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val agent = AgentId("main")
private val session = SessionId("s1")

private fun user(text: String, id: String? = null) = SessionEntry.UserMessage(text, submissionId = id, writtenAt = 1)
private fun reply(text: String, id: String? = null) = SessionEntry.AssistantMessage(text, id, writtenAt = 1)

/** Appends, discards and deletes in turn, checking after each that the stored projection is what the log rebuilds to. */
internal suspend fun SessionLogStore.assertProjectionsMatchLog(sessions: List<SessionId>) {
    for (id in sessions) assertEquals(rebuilt(id).takeIf { summary(id) != null }, summary(id)?.projection, "projection of $id")
}

val SessionLogStoreTest by testSuite(testConfig = TestConfig.testScope(true)) {
    suspend fun TestScope.store(block: suspend (SessionLogStore) -> Unit) = inMemoryDatabase().use { block(it.sessions) }

    test("entries read back in order with their positions, ids and run ids") {
        testScope.store { store ->
            val started = SessionEntry.RunStarted("run-1", "user", "builtin", writtenAt = 1)
            store.append(agent, session, listOf(SessionEntry.Started("go", writtenAt = 1), user("hi", "u1"), started))
            store.append(agent, session, listOf(reply("hello", "a1")))
            assertEquals(listOf(SessionEntry.Started("go", writtenAt = 1), user("hi", "u1"), started, reply("hello", "a1")), store.entries(session))
            val rows = store.rows(session)
            assertEquals(listOf(0L, 1L, 2L, 3L), rows.map { it.seq })
            assertEquals(listOf("started", "user", "run_started", "assistant"), rows.map { it.type })
            assertEquals(listOf(null, "u1", "run-1", "a1"), rows.map { it.protocolId })
            assertEquals("run-1", rows[2].runId)
            assertEquals(rows.map { it.gseq }.sorted(), rows.map { it.gseq })
            assertTrue(store.entries(SessionId("none")).isEmpty())
        }
    }

    test("attribution follows retained boundaries across batches and stops at run end") {
        testScope.store { store ->
            val start = SessionEntry.RunStarted("r", "user", "builtin")
            val end = SessionEntry.RunEnded("r", RunEndOutcome.Completed)
            store.create(agent, session, listOf(user("outside"), start, user("inside")))
            store.append(agent, session, listOf(reply("reply"), end, user("after")))
            assertEquals(listOf(null, "r", "r", "r", "r", null), store.rows(session).map { it.runId })
            store.discard(agent, session, setOf(2, 3), 10)
            store.purge(11)
            val page = store.range(session, 1, 5, 3)
            assertEquals(listOf(1, 2, 3), page.entries.map { it.seq })
            assertEquals(listOf("r", "r", "r"), page.entries.map { it.runId })
            assertTrue(page.entries.drop(1).all { it.entry is SessionEntry.Discarded })
            assertEquals(4, page.next)
            assertTrue(page.rewrite != null)
        }
    }

    test("imports attribute only entries with preceding run evidence") {
        testScope.store { store ->
            val start = SessionEntry.RunStarted("r", "user", "builtin")
            val end = SessionEntry.RunEnded("r", RunEndOutcome.Completed)
            store.import("test", 1, sequenceOf(ImportedSession(agent, session, listOf(user("orphan"), end, reply("unknown"), start, reply("known")))))
            assertEquals(listOf(null, "r", null, "r", "r"), store.rows(session).map { it.runId })
        }
    }

    test("reconciling skips live identities and refuses a different entry under one") {
        testScope.store { store ->
            store.append(agent, session, listOf(user("same", "first")))
            assertEquals(listOf(reply("r", "second")), store.append(agent, session, listOf(user("same", "first"), reply("r", "second")), reconcile = true))
            assertEquals(emptyList(), store.append(agent, session, listOf(user("same", "first")).map { it.withWrittenAt(2) }, reconcile = true))
            assertFailsWith<SessionCommitConflict> { store.append(agent, session, listOf(reply("different", "second")), reconcile = true) }
            assertFailsWith<SessionCommitConflict> { store.append(agent, SessionId("other"), listOf(reply("a", "x"), reply("b", "x")), reconcile = true) }
            assertEquals(2, store.entries(session).size)
            assertTrue(store.entries(SessionId("other")).isEmpty())
        }
    }

    test("appending nothing creates no Session") {
        testScope.store { store ->
            assertEquals(emptyList(), store.append(agent, session, emptyList(), reconcile = true))
            assertNull(store.summary(session))
        }
    }

    test("creating a Session whose id is taken writes nothing") {
        testScope.store { store ->
            assertTrue(store.create(agent, session, listOf(user("first"))))
            assertFalse(store.create(agent, session, listOf(user("second"))))
            assertFalse(store.create(AgentId("other"), session, listOf(user("third"))))
            assertEquals(listOf(user("first")), store.entries(session))
            assertEquals(agent, store.summary(session)?.agentId)
        }
    }

    test("a Session belongs to the first Agent that wrote it") {
        testScope.store { store ->
            store.append(agent, session, listOf(user("hi")))
            assertFailsWith<IllegalArgumentException> { store.append(AgentId("other"), session, listOf(user("again"))) }
            assertFailsWith<IllegalArgumentException> { store.delete(AgentId("other"), session) }
            assertEquals(listOf(session), store.summaries(agent).map { it.sessionId })
            assertEquals(emptyList(), store.summaries(AgentId("other")))
        }
    }

    test("a tombstone discards positions without taking one, and its entries leave the projection") {
        testScope.store { store ->
            store.append(agent, session, listOf(SessionEntry.Started("", writtenAt = 1), user("first question", "u1"), reply("answer", "a1"), user("second", "u2")))
            assertEquals("first question", store.summary(session)!!.projection.title)
            store.discard(agent, session, setOf(1, 2), at = 50)
            assertEquals(listOf(SessionEntry.Started("", writtenAt = 1), SessionEntry.Discarded(50), SessionEntry.Discarded(50), user("second", "u2")), store.entries(session))
            val projection = store.summary(session)!!.projection
            assertEquals("second", projection.title)
            assertEquals(4, projection.entries)
            store.append(agent, session, listOf(reply("fresh", "a1")))
            assertEquals(4, store.entries(session).indexOf(reply("fresh", "a1")))
            store.discard(agent, session, setOf(1, 2, 3), at = 60)
            assertEquals(listOf(SessionEntry.Discarded(50), SessionEntry.Discarded(50), SessionEntry.Discarded(60)), store.entries(session).drop(1).take(3))
            store.assertProjectionsMatchLog(listOf(session))
        }
    }

    test("an identity that was discarded can be appended again") {
        testScope.store { store ->
            val call = SessionEntry.ToolCall(ToolCallId("call_0"), "read", "{}", writtenAt = 1)
            store.append(agent, session, listOf(call))
            store.discard(agent, session, setOf(0), at = 5)
            assertEquals(listOf(call.copy(args = "{\"a\":1}")), store.append(agent, session, listOf(call.copy(args = "{\"a\":1}")), reconcile = true))
        }
    }

    test("deleting a Session removes its rows and projection at once") {
        testScope.store { store ->
            store.append(agent, session, listOf(user("one", "u"), user("two", "v")))
            store.discard(agent, session, setOf(0), at = 5)
            store.append(agent, SessionId("s2"), listOf(user("keep")))
            store.delete(agent, session)
            assertNull(store.summary(session))
            assertEquals(emptyList(), store.entries(session))
            assertEquals(0, store.rows(session).size)
            assertEquals(1, store.entries(SessionId("s2")).size)
            store.assertProjectionsMatchLog(listOf(session, SessionId("s2")))
        }
    }

    test("purging drops discarded payloads after retention and keeps position, type and identity") {
        testScope.store { store ->
            store.append(agent, session, listOf(user("secret", "u1"), reply("kept", "a1")))
            store.discard(agent, session, setOf(0), at = 100)
            assertEquals(0, store.purge(before = 100))
            assertEquals(1, store.purge(before = 101))
            assertEquals(0, store.purge(before = 101))
            val rows = store.rows(session).filter { it.seq >= 0 }
            assertEquals(listOf(null, "{\"type\":\"assistant\",\"text\":\"kept\",\"messageId\":\"a1\",\"writtenAt\":1}"), rows.map { it.body })
            assertEquals(listOf("user", "assistant"), rows.map { it.type })
            assertEquals(listOf("u1", "a1"), rows.map { it.protocolId })
            assertEquals(listOf(SessionEntry.Discarded(100), reply("kept", "a1")), store.entries(session))
        }
    }

    test("a rebuild equals incremental maintenance across appends, discards, deletes and imports") {
        testScope.store { store ->
            val other = SessionId("s2")
            val imported = SessionId("legacy")
            store.assertProjectionsMatchLog(listOf(session, other, imported))
            store.append(agent, session, listOf(SessionEntry.Started("", writtenAt = 1), SessionEntry.Settings(SessionSettings(), writtenAt = 1), user("title me", "u1")))
            store.append(agent, other, listOf(user("other", "o1"), SessionEntry.Outcome(report = true, writtenAt = 1)))
            store.import("legacy-files", 1, sequenceOf(ImportedSession(agent, imported, listOf(user("old chat"), reply("old reply", "old"), SessionEntry.Discarded(3), SessionEntry.Details("Named", favorite = true)))))
            store.assertProjectionsMatchLog(listOf(session, other, imported))
            store.append(agent, session, listOf(SessionEntry.Details("Renamed", writtenAt = 2), reply("done", "a1")))
            store.discard(agent, session, setOf(2), at = 9)
            store.discard(agent, imported, setOf(0, 1), at = 9)
            store.assertProjectionsMatchLog(listOf(session, other, imported))
            assertEquals("Renamed", store.summary(session)!!.projection.details.title)
            store.delete(agent, other)
            store.rebuild()
            store.assertProjectionsMatchLog(listOf(session, other, imported))
            assertEquals(listOf(session, imported).sortedBy { it.value }, store.summaries(agent).map { it.sessionId }.sortedBy { it.value })
        }
    }

    test("an import writes every Session with its receipt, once") {
        testScope.store { store ->
            assertTrue(!store.imported("sessions"))
            val total = store.import("sessions", 7, sequenceOf(ImportedSession(agent, session, listOf(user("a"), reply("b"))), ImportedSession(agent, SessionId("s2"), listOf(user("c")))))
            assertEquals(3L, total)
            assertTrue(store.imported("sessions"))
            assertNull(store.import("sessions", 8, sequenceOf(ImportedSession(agent, SessionId("s3"), listOf(user("d"))))))
            assertEquals(2, store.entries(session).size)
            assertTrue(store.entries(SessionId("s3")).isEmpty())
        }
    }

    test("a failed import rolls back every Session and leaves no receipt") {
        testScope.store { store ->
            val failing = sequence {
                yield(ImportedSession(agent, session, listOf(user("a"))))
                error("second Session is corrupt")
            }
            assertFailsWith<IllegalStateException> { store.import("sessions", 7, failing) }
            assertTrue(!store.imported("sessions"))
            assertNull(store.summary(session))
            assertEquals(0, store.rows(session).size)
            store.append(agent, SessionId("s2"), listOf(user("existing")))
            assertFailsWith<IllegalStateException> { store.import("sessions", 7, sequenceOf(ImportedSession(agent, SessionId("s2"), listOf(user("clash"))))) }
            assertTrue(!store.imported("sessions"))
        }
    }

    test("an entry of an unknown type survives a round trip") {
        testScope.store { store ->
            val raw = Json.parseToJsonElement("""{"type":"future_thing","writtenAt":3,"payload":{"a":[1,2]}}""") as JsonObject
            store.append(agent, session, listOf(SessionEntry.Unknown(raw), user("after")))
            assertEquals(SessionEntry.Unknown(raw), store.entries(session).first())
            assertEquals("future_thing", store.rows(session).first().type)
        }
    }
}
