package kinuvo.server.storage

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlin.test.*

val ExecutionGrantStoreTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("rotation keeps ownership while revoking and regranting inherits nothing") {
        testScope.inMemoryDatabase().use { database ->
            val store = database.executionGrants
            val agent = AgentId("a")
            val session = SessionId("s")
            store.grant(ExecutionGrantRecord("first", "friend", "old-hash", setOf(agent), 100))
            store.claim("old-hash", agent, session, 1)
            store.rotate("friend", "new-hash", 200)
            assertFalse(store.owns("old-hash", agent, session, 2))
            assertTrue(store.owns("new-hash", agent, session, 2))
            store.revoke("friend")
            assertFailsWith<IllegalArgumentException> { store.rotate("friend", "revived-hash", 300) }
            store.grant(ExecutionGrantRecord("second", "friend", "fresh-hash", setOf(agent), 300))
            assertEquals("second", store.all().single().identity)
            assertFalse(store.owns("fresh-hash", agent, session, 2))
        }
    }

    test("expiry and narrowed scope survive renewal") {
        testScope.inMemoryDatabase().use { database ->
            val store = database.executionGrants
            val agent = AgentId("a")
            val session = SessionId("s")
            store.grant(ExecutionGrantRecord("identity", "friend", "old-hash", setOf(agent), 100))
            store.claim("old-hash", agent, session, 1)
            assertTrue(store.owns("old-hash", agent, session, 99))
            assertFalse(store.owns("old-hash", agent, session, 100))
            assertFailsWith<IllegalArgumentException> { store.claim("old-hash", agent, SessionId("other"), 100) }
            store.grant(ExecutionGrantRecord("ignored", "friend", "narrow-hash", setOf(AgentId("b")), 200))
            store.rotate("friend", "renewed-hash", 400)
            assertEquals("identity", store.all().single().identity)
            assertEquals(setOf(AgentId("b")), store.all().single().agentIds)
            assertFalse(store.owns("renewed-hash", agent, session, 201))
        }
    }

    test("Session creation and grant ownership commit or roll back together") {
        testScope.inMemoryDatabase().use { database ->
            val store = database.executionGrants
            val agent = AgentId("a")
            val session = SessionId("s")
            store.grant(ExecutionGrantRecord("identity", "friend", "hash", setOf(agent), 100))
            assertFailsWith<IllegalStateException> {
                database.transaction {
                    assertTrue(database.sessions.create(agent, session, listOf(SessionEntry.Started("", writtenAt = 1))))
                    store.claim("hash", agent, session, 1)
                    error("rollback")
                }
            }
            assertNull(database.sessions.summary(session))
            assertFalse(store.owns("hash", agent, session, 1))
            database.transaction {
                assertTrue(database.sessions.create(agent, session, listOf(SessionEntry.Started("", writtenAt = 1))))
                store.claim("hash", agent, session, 1)
            }
            assertTrue(store.owns("hash", agent, session, 1))
            database.sessions.delete(agent, session)
            assertFalse(store.owns("hash", agent, session, 1))
        }
    }
}
