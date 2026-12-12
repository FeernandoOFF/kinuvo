package kinuvo.server.execution

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.SessionId
import kinuvo.server.TestHome
import kinuvo.server.inMemoryDatabase
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.readText
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.sources.clockOf
import kinuvo.testing.fixedSources
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class ExecutionFixture(val home: TestHome = TestHome()) {
    val agent = home.agent.id
    val archive = ExecutionArchive(home.files.home)
    val connection = HarnessConnection("c", "ACP", ExecutionConnection.Acp(listOf("mock")))
    val registration = AgentRegistration(agent, "External", "c", cwd = "/tmp")
    fun source(id: String, agentId: AgentId = agent) = Path(home.files.sessions(agentId), "$id.execution.json")
    suspend fun database(): KinuvoDatabase = inMemoryDatabase(home.files.home)
    fun import(database: KinuvoDatabase) = ExecutionImport(home.files, database, archive, fixedSources().copy(clock = clockOf { 500L }))
    fun write(id: String, record: ExecutionRecovery) = writeAtomically(source(id), ProtocolJson.encodeToString(ExecutionRecovery.serializer(), record))
    fun record(id: String, externalSessionId: String = "ext-$id") = ExecutionRecovery(agent, SessionId(id), connection, registration, "g-$id", externalSessionId = externalSessionId)
}

val ExecutionImportTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a legacy execution record imports, then its sidecar is archived and deleted") {
        with(testScope) {
            val fixture = ExecutionFixture()
            val record = fixture.record("s1")
            fixture.write("s1", record)
            val original = fixture.source("s1").readText()
            fixture.database().use { database ->
                fixture.import(database).run()
                assertEquals(listOf(record), RoomExecutionRecoveryStore(database).load())
                assertTrue(database.executionBindings.imported())
                assertFalse(fixture.source("s1").exists())
                assertEquals(original, fixture.archive.file(fixture.agent, SessionId("s1")).readText())
            }
        }
    }

    test("a second start does not import again, even when a file reappears") {
        with(testScope) {
            val fixture = ExecutionFixture()
            val record = fixture.record("s1")
            fixture.database().use { database ->
                fixture.write("s1", record)
                fixture.import(database).run()
                fixture.write("s1", record.copy(lost = true))
                fixture.import(database).run()
                assertEquals(listOf(record), RoomExecutionRecoveryStore(database).load())
                assertFalse(fixture.source("s1").exists())
            }
        }
    }

    test("a corrupt sidecar rolls the whole import back, keeps every file and retries") {
        with(testScope) {
            val fixture = ExecutionFixture()
            val good = fixture.record("good")
            fixture.write("good", good)
            writeAtomically(fixture.source("torn"), "{broken")
            fixture.database().use { database ->
                assertFailsWith<ExecutionImportFailed> { fixture.import(database).run() }
                assertFalse(database.executionBindings.imported())
                assertTrue(RoomExecutionRecoveryStore(database).load().isEmpty())
                assertTrue(fixture.source("good").exists() && fixture.source("torn").exists())
                assertFalse(fixture.archive.file(fixture.agent, SessionId("good")).exists())

                fixture.write("torn", fixture.record("torn"))
                fixture.import(database).run()
                assertEquals(2, RoomExecutionRecoveryStore(database).load().size)
                assertTrue(database.executionBindings.imported())
            }
        }
    }

    test("an import interrupted after its receipt resumes archiving and imports nothing twice") {
        with(testScope) {
            val fixture = ExecutionFixture()
            val record = fixture.record("left")
            fixture.write("left", record)
            fixture.database().use { database ->
                fixture.import(database).run()
                fixture.write("left", record)
                fixture.import(database).run()
                assertFalse(fixture.source("left").exists())
                assertEquals(listOf(record), RoomExecutionRecoveryStore(database).load())
            }
        }
    }

    test("an empty home still gets its receipt") {
        with(testScope) {
            val fixture = ExecutionFixture()
            fixture.database().use { database ->
                fixture.import(database).run()
                assertTrue(database.executionBindings.imported())
            }
        }
    }
}
