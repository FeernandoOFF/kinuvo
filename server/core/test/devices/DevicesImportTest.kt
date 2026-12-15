package kinuvo.server.devices

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.push.PushSubscription
import kinuvo.server.DeviceAuth
import kinuvo.server.PairedDevice
import kinuvo.server.TestHome
import kinuvo.server.inMemoryDatabase
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.readText
import kinuvo.server.plugin.sha256
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.storage.Role
import kinuvo.sources.clockOf
import kinuvo.testing.fixedSources
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private val now = Instant.parse("2026-10-10T00:00:00Z")

private fun hash(token: String) = sha256(token.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

private fun legacy(id: String, token: String, management: Boolean = false, expiresAt: Instant = now + 30.days, tools: Set<DeviceToolKind> = emptySet(), phone: String? = null) =
    PairedDevice("phone $id", hash(token), "2026-09-01T00:00:00Z", tools, "2026-10-09T00:00:00Z", id, management, expiresAt.toString(), PushSubscription("https://relay.test/$id", "key", "auth", urgent = true, activity = true).takeIf { id == "manager" }, phone)

private class DevicesFixture(val home: TestHome = TestHome()) {
    val file = Path(home.files.home, DevicesImport.FILE)
    val archive = DevicesArchive(home.files.home)
    suspend fun database(): KinuvoDatabase = inMemoryDatabase(home.files.home)
    fun import(database: KinuvoDatabase) = DevicesImport(file, database, archive, fixedSources().copy(clock = clockOf { 500L }))
    fun write(vararg devices: PairedDevice) = writeAtomically(file, Json.encodeToString(mapOf("devices" to devices.toList())))
}

val DevicesImportTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a fresh home gets its Owner and receipt, and nothing to archive") {
        with(testScope) {
            val fixture = DevicesFixture()
            fixture.database().use { database ->
                fixture.import(database).run()
                assertTrue(database.ownership.imported())
                val snapshot = database.ownership.snapshot()
                assertEquals(listOf(Role.Owner), snapshot.users.map { it.role })
                assertEquals(500, snapshot.users.single().createdAt)
                assertTrue(snapshot.devices.isEmpty())
                assertFalse(fixture.archive.file().exists())
            }
        }
    }

    test("existing Devices import under the Owner with capabilities from their management flag, then the file is archived") {
        with(testScope) {
            val fixture = DevicesFixture()
            fixture.write(
                legacy("manager", "manager-token", management = true, tools = setOf(DeviceToolKind.Sleep), phone = "nodekey:phone"),
                legacy("ordinary", "ordinary-token"),
                legacy("expired", "expired-token", expiresAt = now - 1.days),
            )
            val original = fixture.file.readText()
            fixture.database().use { database ->
                fixture.import(database).run()
                val snapshot = database.ownership.snapshot()
                val owner = snapshot.users.single()
                assertTrue(snapshot.devices.all { it.userId == owner.id })
                assertEquals(setOf("manager", "ordinary", "expired"), snapshot.devices.map { it.id }.toSet())
                assertEquals(setOf(Capability.Device, Capability.Management), snapshot.find(hash("manager-token"))?.token?.capabilities)
                assertEquals(setOf(Capability.Device), snapshot.find(hash("ordinary-token"))?.token?.capabilities)
                assertEquals(setOf(DeviceToolKind.Sleep), snapshot.device("manager")?.tools)
                assertEquals("nodekey:phone", snapshot.device("manager")?.tailcatPhone)
                assertEquals("https://relay.test/manager", snapshot.device("manager")?.push?.endpoint)

                val auth = DeviceAuth { now }.also { it.load(database) }
                assertTrue(auth.valid("manager-token") && auth.management("manager-token"))
                assertTrue(auth.valid("ordinary-token") && !auth.management("ordinary-token"))
                assertFalse(auth.valid("expired-token"))
                assertEquals(setOf("manager", "ordinary", "expired"), auth.paired("manager-token").map { it.id }.toSet())
                assertEquals("manager", auth.paired("manager-token").single { it.current }.id)

                assertFalse(fixture.file.exists())
                assertEquals(original, fixture.archive.file().readText())
            }
        }
    }

    test("a second start does not import again, even when the file reappears") {
        with(testScope) {
            val fixture = DevicesFixture()
            fixture.write(legacy("first", "first-token"))
            fixture.database().use { database ->
                fixture.import(database).run()
                fixture.write(legacy("second", "second-token"))
                fixture.import(database).run()
                assertEquals(listOf("first"), database.ownership.snapshot().devices.map { it.id })
                assertFalse(fixture.file.exists())
            }
        }
    }

    test("an import interrupted after its receipt resumes archiving and imports nothing twice") {
        with(testScope) {
            val fixture = DevicesFixture()
            fixture.write(legacy("left", "left-token"))
            fixture.database().use { database ->
                fixture.import(database).run()
                fixture.write(legacy("left", "left-token"))
                writeAtomically(fixture.archive.file(), "partial copy", private = true)
                fixture.import(database).run()
                assertFalse(fixture.file.exists())
                assertNotNull(Json.parseToJsonElement(fixture.archive.file().readText()))
                assertEquals(listOf("left"), database.ownership.snapshot().devices.map { it.id })
            }
        }
    }

    test("a corrupt file rolls the import back, is kept, names the store and retries once fixed") {
        with(testScope) {
            val fixture = DevicesFixture()
            writeAtomically(fixture.file, """{"devices":[{"name":"incomplete","tokenSha256":"hash","pairedAt":"2026-01-01T00:00:00Z"}]}""")
            fixture.database().use { database ->
                val failure = assertFailsWith<DevicesImportFailed> { fixture.import(database).run() }
                assertTrue("devices" in failure.message.orEmpty())
                assertFalse(database.ownership.imported())
                assertTrue(fixture.file.exists())
                assertTrue(database.ownership.snapshot().users.isEmpty())

                fixture.write(legacy("fixed", "fixed-token"))
                fixture.import(database).run()
                assertEquals(listOf("fixed"), database.ownership.snapshot().devices.map { it.id })
            }
        }
    }

    test("a failed archive keeps the file and names the store") {
        with(testScope) {
            val fixture = DevicesFixture()
            fixture.write(legacy("kept", "kept-token"))
            writeAtomically(Path(fixture.home.files.home, "archive"), "in the way")
            fixture.database().use { database ->
                val failure = assertFailsWith<DevicesImportFailed> { fixture.import(database).run() }
                assertTrue("devices" in failure.message.orEmpty())
                assertTrue(fixture.file.exists())
                assertTrue(database.ownership.imported())
            }
        }
    }
}
