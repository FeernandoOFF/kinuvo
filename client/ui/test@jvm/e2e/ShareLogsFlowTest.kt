package kinuvo.ui.e2e

import kinuvo.ui.e2e.ShareLogsFlowTestFixture.FakeLogSharing

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.diagnostics.LogSharing
import kinuvo.ui.fileRevealer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class ShareLogsFlowTestFixture {
    val revealed = mutableListOf<String>()

    class FakeLogSharing(var crashed: Boolean) : LogSharing {
        var bundles = 0
        override fun crashedLastTime() = crashed
        override fun dismissCrash() { crashed = false }
        override suspend fun bundle(): String { bundles++; return "/test/kinuvo-logs.zip" }
    }

     fun restore() { fileRevealer = {} }
}

val ShareLogsFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ShareLogsFlowTestFixture() } closeWith { restore() } asContextForEach {
        test("shares the logs from settings") {
            with(it) {
                val sharing = FakeLogSharing(crashed = false)
                fileRevealer = { revealed += it }
                appTest("share-logs", logSharing = sharing) {
                    startChat()
                    tap("Agents and sessions")
                    tap("Home")
                    tap("Settings")
                    scrollTo("Share logs")
                    screenshot("settings")
                    tap("Share logs")
                    await("Share logs")
                }
                assertEquals(1, sharing.bundles)
                assertEquals(listOf("/test/kinuvo-logs.zip"), revealed)
            }
        }

        test("offers to share after a crash at launch") {
            with(it) {
                val sharing = FakeLogSharing(crashed = true)
                fileRevealer = { revealed += it }
                appTest("share-logs-crash", logSharing = sharing) {
                    await("Kinuvo closed unexpectedly")
                    screenshot("crash-prompt")
                    tap("Share logs")
                    gone("Kinuvo closed unexpectedly")
                }
                assertEquals(1, sharing.bundles)
                assertEquals(listOf("/test/kinuvo-logs.zip"), revealed)
                assertTrue(!sharing.crashed)
            }
        }

        test("dismissing the crash prompt shares nothing") {
            with(it) {
                val sharing = FakeLogSharing(crashed = true)
                fileRevealer = { revealed += it }
                appTest("share-logs-dismiss", logSharing = sharing) {
                    await("Kinuvo closed unexpectedly")
                    tap("Cancel")
                    gone("Kinuvo closed unexpectedly")
                }
                assertEquals(0, sharing.bundles)
                assertTrue(revealed.isEmpty())
                assertTrue(!sharing.crashed)
            }
        }
    }
}
