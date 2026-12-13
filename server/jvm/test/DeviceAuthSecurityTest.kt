package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.storage.KinuvoDatabase
import kinuvo.testing.server.inMemoryDatabase
import kotlinx.io.files.Path
import kotlin.test.*
import kinuvo.protocol.operation.Capability
import kotlin.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.days
import kinuvo.server.DeviceAuth

private class DeviceAuthSecurityTestFixture {
    var time = Instant.parse("2026-10-10T00:00:00Z")
    val auth = DeviceAuth { time }
    lateinit var database: KinuvoDatabase

    suspend fun open() = apply {
        database = inMemoryDatabase(Path("unused"))
        auth.load(database)
    }

    fun close() = database.close()
}

val DeviceAuthSecurityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DeviceAuthSecurityTestFixture() } closeWith { close() } asContextForEach {
        test("pairing is explicit single use and cannot be used when disabled") {
            with(open()) {
                assertEquals("", auth.pairingCode)
                assertNull(auth.authenticate("phone", null, "123456"))
                val code = auth.currentPairingCode()
                assertEquals(64, code.length)
                auth.pairable = false
                assertNull(auth.authenticate("phone", null, code))
                auth.pairable = true
                val token = assertNotNull(auth.authenticate("phone", null, code))
                assertNull(auth.authenticate("other", null, code))
                assertEquals("", auth.pairingCode)
                val stored = database.ownership.snapshot()
                assertEquals(listOf(Capability.Device, Capability.Management).toSet(), stored.tokens.single().capabilities)
                assertTrue(stored.tokens.none { token in listOf(it.id, it.tokenSha256) })
            }
        }

        test("guesses consume a bounded budget without opening another window") {
            with(open()) {
                val code = auth.currentPairingCode()
                repeat(10) { assertNull(auth.authenticate("attacker", null, "wrong")) }
                assertNull(auth.authenticate("attacker", null, code))
                assertEquals("", auth.pairingCode)
                assertNull(auth.authenticate("attacker", null, code))
            }
        }

        test("rotation keeps device identity and invalidates old tokens") {
            with(open()) {
                val token = assertNotNull(auth.authenticate("owner", null, auth.currentPairingCode()))
                assertTrue(auth.management(token))
                val id = auth.paired(token).single().id
                val replacement = auth.rotate(token)
                assertFalse(auth.valid(token))
                assertTrue(auth.valid(replacement))
                assertEquals(id, auth.paired(replacement).single().id)
                val ordinary = assertNotNull(auth.authenticate("ordinary", null, auth.pairing(true, false)!!.code))
                assertFalse(auth.management(ordinary))
                auth.revoke(id)
                assertFalse(auth.valid(replacement))
                assertTrue(auth.valid(ordinary))
            }
        }

        test("cookie credentials survive restart and expire with the device") {
            with(open()) {
                val token = assertNotNull(auth.authenticate("owner", null, auth.currentPairingCode()))
                assertEquals(90.days.inWholeSeconds.toInt(), auth.cookieMaxAge(token))
                val restarted = DeviceAuth { time }.also { it.load(database) }
                assertTrue(restarted.valid(token))
                assertEquals(auth.cookieMaxAge(token), restarted.cookieMaxAge(token))
                assertNull(auth.cookieMaxAge(auth.sessionToken()))
                time += 12.hours
                assertTrue(auth.valid(token))
                assertEquals((90.days - 12.hours).inWholeSeconds.toInt(), auth.cookieMaxAge(token))
                val replacement = restarted.rotate(token)
                assertNull(restarted.cookieMaxAge(token))
                assertEquals(90.days.inWholeSeconds.toInt(), restarted.cookieMaxAge(replacement))
                time += 90.days
                assertFalse(restarted.valid(token))
                assertFalse(restarted.valid(replacement))
                assertNull(restarted.cookieMaxAge(replacement))
            }
        }
    }
}
