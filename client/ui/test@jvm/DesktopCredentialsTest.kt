package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.test.*

private class DesktopCredentialsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val DesktopCredentialsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DesktopCredentialsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("preferences are owner only") {
            with(it) {
                val dir = temporaryDirectories.create("private-preferences").toFile()
                FilePreferences(dir)["servers"] = "[]"
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(dir.resolve("desktop.json").toPath()))
            }
        }

        test("mac keychain round trip survives a store restart without plaintext files") {
            with(it) {
                if (currentPlatform != Platform.MacOS) return@test
                val dir = temporaryDirectories.create("secure-devices").toFile()
                val server = "wss://test-${UUID.randomUUID()}.invalid/ws"
                val token = UUID.randomUUID().toString().replace("-", "")
                val credentials = DesktopCredentials(dir)
                try {
                    assertNull(credentials.read(server))
                    credentials.write(server, token)
                    assertEquals(token, DesktopCredentials(dir).read(server))
                    assertTrue(dir.listFiles().orEmpty().none { it.readText().contains(token) })
                } finally { credentials.delete(server) }
                assertNull(DesktopCredentials(dir).read(server))
            }
        }

        test("mac keychain stores a tailcat link") {
            with(it) {
                if (currentPlatform != Platform.MacOS) return@test
                val credentials = DesktopCredentials(temporaryDirectories.create("tailcat-link").toFile())
                val server = "tailcat://test-${UUID.randomUUID()}.link"
                val link = """{"address":"100.64.0.1:443","key":"nodekey:ab\\/cd","name":"Phone \"Fold\"","payload":"{\\"code\\":\\"x\\"}"}"""
                try {
                    credentials.write(server, link)
                    assertEquals(link, credentials.read(server))
                } finally { credentials.delete(server) }
            }
        }
    }
}
