package kinuvo.server.plugin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.test.assertTrue

val AgentProgressTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("progress keeps approvals on screen and bounds details") {
        val text = AgentProgress.ApprovalRequested("shell", "x".repeat(5000)).voiceText()
        assertTrue(text.contains("never by voice"))
        assertTrue(text.length < 600)
        assertTrue(AgentProgress.ApprovalResolved(false).voiceText().contains("denied"))
        assertTrue(AgentProgress.ApprovalResolved(null).voiceText().contains("do not assume"))
    }
}
