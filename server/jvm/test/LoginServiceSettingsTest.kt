package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class LoginServiceSettingsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val userHome = temporaryDirectories.create("login-service").toString()
}

val LoginServiceSettingsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { LoginServiceSettingsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("keeps what the service serves") {
            with(it) {
                assertNull(LoginServiceSettings.read(userHome))
                val settings = LoginServiceSettings("/data/kinuvo", ServeOptions("127.0.0.1", 8791, tailscale = true, tailscalePort = 8443))
                LoginServiceSettings.write(settings, userHome)
                assertEquals(settings, LoginServiceSettings.read(userHome))
            }
        }
    }
}
