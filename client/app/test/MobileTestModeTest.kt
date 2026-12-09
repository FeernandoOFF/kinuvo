package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.*
import kotlin.test.*

private class MobileTestModeTestFixture {
    val android = """{"schema":"1","applicationId":"com.feernandooff.kinuvo.full","runId":"test-1","expiresAt":"2000","websocketUrl":"ws://127.0.0.1:18081/ws"}"""
}

val MobileTestModeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { MobileTestModeTestFixture() } asContextForEach {
        test("validates identity expiry and loopback transport") {
            with(it) {
                assertNotNull(MobileTestOverride.read(android, "com.feernandooff.kinuvo.full", 1000, true))
                assertNull(MobileTestOverride.read(android, "other.app", 1000, true))
                assertNull(MobileTestOverride.read(android, "com.feernandooff.kinuvo.full", 2000, true))
                for ((old, replacement) in listOf("127.0.0.1" to "remote.example", "ws://" to "wss://", "18081" to "99999", "test-1" to "", "\"1\"" to "\"2\"")) {
                    assertNull(MobileTestOverride.read(android.replace(old, replacement), "com.feernandooff.kinuvo.full", 1000, true))
                }
                assertNull(MobileTestOverride.read("broken", "com.feernandooff.kinuvo.full", 1000, true))
                assertNotNull(MobileTestOverride.read("""{"e2eRunId":"ios-1","e2eExpiresAt":"2000","e2eWebsocketUrl":"ws://127.0.0.1:18081/ws"}""", "com.feernandooff.kinuvo", 1000, false))
            }
        }

        test("test launches use ordinary remote servers and isolated storage") {
            with(it) {
                val config = MobileTestOverride.read(android, "com.feernandooff.kinuvo.full", 1000, true)!!
                val first = MobileTestMode(config)
                val servers = first.servers!!
                assertTrue(servers.onboardingComplete)
                assertTrue(servers.all.isEmpty())
                val remote = servers.remember(Server.Remote(config.websocketUrl), "test-token")
                servers.select(remote)
                assertEquals(remote, servers.current)
                val second = MobileTestMode(config)
                assertTrue(second.servers!!.all.isEmpty())
                assertNull(second.credentials.read(config.websocketUrl))
                assertNull(MobileTestMode(null).servers)
            }
        }
    }
}
