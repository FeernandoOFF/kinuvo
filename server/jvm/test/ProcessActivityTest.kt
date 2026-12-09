package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import kotlin.test.assertEquals

val ProcessActivityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("holds the activity until every holder releases it") {
        val reason = "Testing process activity ${ProcessHandle.current().pid()}"
        val activity = ProcessActivity(reason)
        val macOS = currentPlatform == Platform.MacOS
        fun held() = ProcessBuilder("pmset", "-g", "assertions").start().inputStream.bufferedReader().readText().contains(reason)
        repeat(2) {
            val first = activity.hold()
            val second = activity.hold()
            if (macOS) assertEquals(true, held())
            first.close(); first.close()
            if (macOS) assertEquals(true, held())
            second.close()
            if (macOS) assertEquals(false, held())
        }
    }
}
