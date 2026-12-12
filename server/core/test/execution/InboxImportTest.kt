package kinuvo.server.execution

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.TestHome
import kinuvo.server.inMemoryDatabase
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.readText
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.store.RoomSessions
import kinuvo.sources.clockOf
import kinuvo.testing.fixedSources
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class InboxFixture(val home: TestHome = TestHome()) {
    val agent = home.agent.id
    val archive = InboxArchive(home.files.home)
    fun source(id: String, agentId: AgentId = agent) = Path(home.files.sessions(agentId), "$id.runinbox.json")
    suspend fun database(): KinuvoDatabase = inMemoryDatabase(home.files.home)
    fun import(database: KinuvoDatabase) = InboxImport(home.files, database, archive, fixedSources().copy(clock = clockOf { 500L }))
    fun write(id: String, record: InboxRecord) = writeAtomically(source(id), ProtocolJson.encodeToString(InboxRecord.serializer(), record))
}

val InboxImportTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a Session's queued claims import, then its sidecar is archived and deleted") {
        with(testScope) {
            val fixture = InboxFixture()
            val id = SessionId("s1")
            val record = InboxRecord(fixture.agent, id, queued = listOf(InboxMessage("m1", SendParams(fixture.agent, id, "hello"), "User", claimed = true)))
            fixture.write("s1", record)
            val original = fixture.source("s1").readText()
            fixture.database().use { database ->
                fixture.import(database).run()
                assertEquals(listOf(record), RoomInboxJournal(database).load())
                assertTrue(database.inbox.imported())
                assertFalse(fixture.source("s1").exists())
                assertEquals(original, fixture.archive.file(fixture.agent, id).readText())
            }
        }
    }

    test("a second start does not import again, even when a file reappears") {
        with(testScope) {
            val fixture = InboxFixture()
            val id = SessionId("s1")
            val record = InboxRecord(fixture.agent, id, queued = listOf(InboxMessage("m1", SendParams(fixture.agent, id, "hello"), "User")))
            fixture.database().use { database ->
                fixture.write("s1", record)
                fixture.import(database).run()
                fixture.write("s1", record.copy(children = listOf("child:1")))
                fixture.import(database).run()
                assertEquals(listOf(record), RoomInboxJournal(database).load())
                assertFalse(fixture.source("s1").exists())
            }
        }
    }

    test("a corrupt sidecar rolls the whole import back, keeps every file and retries") {
        with(testScope) {
            val fixture = InboxFixture()
            val good = InboxRecord(fixture.agent, SessionId("good"), queued = listOf(InboxMessage("m1", SendParams(fixture.agent, SessionId("good"), "hello"), "User")))
            fixture.write("good", good)
            writeAtomically(fixture.source("torn"), "{broken")
            fixture.database().use { database ->
                assertFailsWith<InboxImportFailed> { fixture.import(database).run() }
                assertFalse(database.inbox.imported())
                assertTrue(RoomInboxJournal(database).load().isEmpty())
                assertTrue(fixture.source("good").exists() && fixture.source("torn").exists())
                assertFalse(fixture.archive.file(fixture.agent, SessionId("good")).exists())

                fixture.write("torn", good.copy(sessionId = SessionId("torn")))
                fixture.import(database).run()
                assertEquals(2, RoomInboxJournal(database).load().size)
                assertTrue(database.inbox.imported())
            }
        }
    }

    test("an import interrupted after its receipt resumes archiving and imports nothing twice") {
        with(testScope) {
            val fixture = InboxFixture()
            val record = InboxRecord(fixture.agent, SessionId("left"), queued = listOf(InboxMessage("m1", SendParams(fixture.agent, SessionId("left"), "hello"), "User")))
            fixture.write("left", record)
            fixture.database().use { database ->
                fixture.import(database).run()
                fixture.write("left", record)
                fixture.import(database).run()
                assertFalse(fixture.source("left").exists())
                assertEquals(listOf(record), RoomInboxJournal(database).load())
            }
        }
    }

    test("an empty home still gets its receipt") {
        with(testScope) {
            val fixture = InboxFixture()
            fixture.database().use { database ->
                fixture.import(database).run()
                assertTrue(database.inbox.imported())
            }
        }
    }

    test("deleting a Session drops its inbox and binding rows, and a hidden one its archived sidecars") {
        with(testScope) {
            val fixture = InboxFixture()
            val executions = ExecutionArchive(fixture.home.files.home)
            fixture.database().use { database ->
                val sessions = RoomSessions(database, fixedSources().copy(clock = clockOf { 1L }), listOf(fixture.archive::delete, executions::delete))
                val ids = listOf("hidden", "visible").associateWith { sessions.createSession(fixture.agent, "").id }
                sessions.append(fixture.agent, ids.getValue("hidden"), SessionEntry.Details(hidden = true))
                for (id in ids.values) {
                    database.inbox.put(fixture.agent, id, ProtocolJson.encodeToString(InboxRecord.serializer(), InboxRecord(fixture.agent, id)))
                    database.executionBindings.put(fixture.agent, id, "{}")
                    writeAtomically(fixture.archive.file(fixture.agent, id), "{}")
                    writeAtomically(executions.file(fixture.agent, id), "{}")
                }
                ids.values.forEach { sessions.deleteSession(fixture.agent, it) }
                assertTrue(database.inbox.all().isEmpty())
                assertTrue(database.executionBindings.all().isEmpty())
                assertFalse(fixture.archive.file(fixture.agent, ids.getValue("hidden")).exists())
                assertFalse(executions.file(fixture.agent, ids.getValue("hidden")).exists())
                assertTrue(fixture.archive.file(fixture.agent, ids.getValue("visible")).exists())
                assertTrue(executions.file(fixture.agent, ids.getValue("visible")).exists())
            }
        }
    }
}
