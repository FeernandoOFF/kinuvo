package kinuvo.server.store

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.TestHome
import kinuvo.sources.clockOf
import kinuvo.testing.fixedSources
import kinuvo.server.inMemoryDatabase
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.readText
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.storage.KinuvoDatabase
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val ordinary = listOf(
    """{"type":"started","instructions":"be brief","writtenAt":10}""",
    """{"type":"user","text":"Plan my week","submissionId":"u1","writtenAt":11}""",
    """{"type":"assistant","text":"Monday first","messageId":"a1","writtenAt":12}""",
    """{"type":"tool_call","id":"c1","name":"read","args":"{}","writtenAt":13}""",
    """{"type":"tool_result","id":"c1","name":"read","output":"ok","writtenAt":14}""",
    """{"type":"discarded","writtenAt":15}""",
    """{"type":"details","title":"Week","favorite":true,"writtenAt":16}""",
)

private fun write(file: Path, lines: List<String>) = writeAtomically(file, lines.joinToString("\n", postfix = "\n"))

private class Fixture(val home: TestHome = TestHome()) {
    val agent = home.agent.id
    val archive = SessionArchive(home.files.home)
    fun source(id: String, agent: AgentId = this.agent) = Path(home.files.sessions(agent), "$id.jsonl")
    suspend fun database(): KinuvoDatabase = inMemoryDatabase(home.files.home)
    fun import(database: KinuvoDatabase) = SessionImport(home.files, database, archive, fixedSources().copy(clock = clockOf { 500L }))
}

val SessionImportTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("an ordinary Session imports with its positions and summary, then its file is archived and deleted") {
        with(testScope) {
            val fixture = Fixture()
            val file = fixture.source("20260101-101010-abcd")
            write(file, ordinary)
            val original = file.readText()
            fixture.database().use { database ->
                fixture.import(database).run()
                val id = SessionId("20260101-101010-abcd")
                val entries = database.sessions.entries(id)
                assertEquals(ordinary.size, entries.size)
                assertEquals(listOf(10L, 11L, 12L, 13L, 14L, 15L, 16L), entries.map { it.writtenAt })
                assertIs<SessionEntry.Discarded>(entries[5])
                val summary = database.sessions.summary(id)!!
                assertEquals(fixture.agent, summary.agentId)
                assertEquals("Week", summary.projection.details.title)
                assertEquals("Plan my week", summary.projection.title)
                assertEquals(ordinary.size, summary.projection.entries)
                assertEquals(summary.projection, database.sessions.rebuilt(id))
                assertTrue(database.sessions.imported("sessions"))
                assertFalse(file.exists())
                assertEquals(original, fixture.archive.file(fixture.agent, id).readText())
                val again = RoomSessions(database, fixedSources().copy(clock = clockOf { 1L })).sessions(fixture.agent)
                assertEquals(listOf(id), again.map { it.id })
            }
        }
    }

    test("a second start does not import again, even when a file reappears") {
        with(testScope) {
            val fixture = Fixture()
            fixture.database().use { database ->
                write(fixture.source("first"), ordinary.take(2))
                fixture.import(database).run()
                write(fixture.source("first"), ordinary.take(4))
                write(fixture.source("second"), ordinary.take(2))
                fixture.import(database).run()
                assertEquals(2, database.sessions.entries(SessionId("first")).size)
                assertTrue(database.sessions.entries(SessionId("second")).isEmpty())
                assertFalse(fixture.source("first").exists())
                assertTrue(fixture.archive.file(fixture.agent, SessionId("second")).exists())
            }
        }
    }

    test("entries of a newer Server import as unknown entries and survive unchanged") {
        with(testScope) {
            val fixture = Fixture()
            val future = """{"type":"future_entry","runId":"r","nested":{"a":[1,2]},"writtenAt":5}"""
            write(fixture.source("future"), listOf(ordinary[0], future, ordinary[1]))
            fixture.database().use { database ->
                fixture.import(database).run()
                val entries = database.sessions.entries(SessionId("future"))
                val unknown = assertIs<SessionEntry.Unknown>(entries[1])
                assertEquals(Json.parseToJsonElement(future) as JsonObject, unknown.raw)
                assertEquals("future_entry", unknown.kind)
                assertEquals(3, entries.size)
            }
        }
    }

    test("a corrupt Session rolls the whole import back, keeps every file and names the store, then retries") {
        with(testScope) {
            val fixture = Fixture()
            write(fixture.source("a-good"), ordinary.take(3))
            write(fixture.source("b-torn"), ordinary.take(2) + """{"type":""")
            fixture.database().use { database ->
                val failure = assertFailsWith<SessionImportFailed> { fixture.import(database).run() }
                assertEquals("sessions", failure.store)
                assertTrue("sessions" in failure.message.orEmpty())
                assertIs<CorruptSession>(failure.cause)
                assertFalse(database.sessions.imported("sessions"))
                assertTrue(database.sessions.entries(SessionId("a-good")).isEmpty())
                assertTrue(fixture.source("a-good").exists() && fixture.source("b-torn").exists())
                assertFalse(fixture.archive.file(fixture.agent, SessionId("a-good")).exists())

                write(fixture.source("b-torn"), ordinary.take(2))
                fixture.import(database).run()
                assertEquals(3, database.sessions.entries(SessionId("a-good")).size)
                assertEquals(2, database.sessions.entries(SessionId("b-torn")).size)
                assertTrue(database.sessions.imported("sessions"))
            }
        }
    }

    test("a Session id owned by two Agents fails the import") {
        with(testScope) {
            val fixture = Fixture()
            val other = fixture.home.store.createAgent("other")
            write(fixture.source("dup"), ordinary.take(2))
            write(fixture.source("dup", other.id), ordinary.take(2))
            fixture.database().use { database ->
                val failure = assertFailsWith<SessionImportFailed> { fixture.import(database).run() }
                assertTrue("dup" in failure.cause?.message.orEmpty())
                assertTrue(fixture.source("dup").exists() && fixture.source("dup", other.id).exists())
            }
        }
    }

    test("an import interrupted after its receipt resumes archiving and imports nothing twice") {
        with(testScope) {
            val fixture = Fixture()
            write(fixture.source("done"), ordinary.take(3))
            write(fixture.source("left"), ordinary.take(2))
            fixture.database().use { database ->
                fixture.import(database).run()
                write(fixture.source("done"), ordinary.take(3))
                fixture.archive.file(fixture.agent, SessionId("done")).let { SystemFileSystem.delete(it) }
                writeAtomically(fixture.archive.file(fixture.agent, SessionId("left")), "partial copy", private = true)
                write(fixture.source("left"), ordinary.take(2))
                fixture.import(database).run()
                assertEquals(3, database.sessions.entries(SessionId("done")).size)
                assertEquals(2, database.sessions.entries(SessionId("left")).size)
                assertFalse(fixture.source("done").exists() || fixture.source("left").exists())
                assertEquals(ordinary.take(2).joinToString("\n", postfix = "\n"), fixture.archive.file(fixture.agent, SessionId("left")).readText())
            }
        }
    }

    test("a failed archive keeps the source and names the store") {
        with(testScope) {
            val fixture = Fixture()
            write(fixture.source("kept"), ordinary.take(2))
            writeAtomically(Path(fixture.home.files.home, "archive"), "in the way")
            fixture.database().use { database ->
                val failure = assertFailsWith<SessionImportFailed> { fixture.import(database).run() }
                assertEquals("sessions", failure.store)
                assertTrue(fixture.source("kept").exists())
                assertTrue(database.sessions.imported("sessions"))
                assertEquals(2, database.sessions.entries(SessionId("kept")).size)
            }
        }
    }

    test("deleting a hidden Session deletes its archived copy, a visible one keeps it") {
        with(testScope) {
            val fixture = Fixture()
            write(fixture.source("hidden"), listOf(ordinary[0], """{"type":"details","hidden":true,"writtenAt":2}"""))
            write(fixture.source("visible"), ordinary.take(2))
            fixture.database().use { database ->
                fixture.import(database).run()
                val sessions = RoomSessions(database, fixedSources().copy(clock = clockOf { 1L }), listOf(fixture.archive::delete))
                assertTrue(fixture.archive.file(fixture.agent, SessionId("hidden")).exists())
                sessions.deleteSession(fixture.agent, SessionId("hidden"))
                sessions.deleteSession(fixture.agent, SessionId("visible"))
                assertFalse(fixture.archive.file(fixture.agent, SessionId("hidden")).exists())
                assertTrue(fixture.archive.file(fixture.agent, SessionId("visible")).exists())
                assertTrue(sessions.sessions(fixture.agent).isEmpty())
            }
        }
    }

    test("an empty home still gets its receipt") {
        with(testScope) {
            val fixture = Fixture()
            fixture.database().use { database ->
                fixture.import(database).run()
                assertTrue(database.sessions.imported("sessions"))
            }
        }
    }
}
