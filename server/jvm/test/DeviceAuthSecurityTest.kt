package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlinx.io.files.Path
import kinuvo.testing.harness.TemporaryDirectories
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*
import kotlin.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.days
import kinuvo.server.DeviceAuth

private class DeviceAuthSecurityTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    var time = Instant.parse("2026-10-10T00:00:00Z")
    val file = temporaryDirectories.create("device-auth-security").resolve("devices.json").toFile()
    val auth = DeviceAuth(Path(file.path)) { time }
}

val DeviceAuthSecurityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DeviceAuthSecurityTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("stored devices require identity access and expiry") {
            with(it) {
                file.writeText("""{"devices":[{"name":"incomplete","tokenSha256":"hash","pairedAt":"2026-01-01T00:00:00Z"}]}""")
                assertFailsWith<kotlinx.serialization.SerializationException> { auth.devices() }
            }
        }

        test("pairing is explicit single use and cannot be used when disabled") {
            with(it) {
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
                assertFalse(file.readText().contains(token))
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file.toPath()))
            }
        }

        test("guesses consume a bounded budget without opening another window") {
            with(it) {
                val code = auth.currentPairingCode()
                repeat(10) { assertNull(auth.authenticate("attacker", null, "wrong")) }
                assertNull(auth.authenticate("attacker", null, code))
                assertEquals("", auth.pairingCode)
                assertNull(auth.authenticate("attacker", null, code))
            }
        }

        test("rotation keeps device identity and invalidates old tokens") {
            with(it) {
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
            with(it) {
                val token = assertNotNull(auth.authenticate("owner", null, auth.currentPairingCode()))
                assertEquals(90.days.inWholeSeconds.toInt(), auth.cookieMaxAge(token))
                val restarted = DeviceAuth(Path(file.path)) { time }
                assertTrue(restarted.valid(token))
                assertEquals(auth.cookieMaxAge(token), restarted.cookieMaxAge(token))
                assertNull(auth.cookieMaxAge(auth.sessionToken()))
                time += 12.hours
                assertTrue(auth.valid(token))
                assertEquals((90.days - 12.hours).inWholeSeconds.toInt(), auth.cookieMaxAge(token))
                val replacement = restarted.rotate(token)
                assertNull(auth.cookieMaxAge(token))
                assertEquals(90.days.inWholeSeconds.toInt(), auth.cookieMaxAge(replacement))
                time += 90.days
                assertFalse(auth.valid(token))
                assertFalse(auth.valid(replacement))
                assertNull(auth.cookieMaxAge(replacement))
            }
        }
    }
}
