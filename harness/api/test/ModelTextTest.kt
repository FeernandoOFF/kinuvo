package kinuvo.harness

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.session.SessionEntry
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val ModelTextTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("voice turns ask for short spoken replies") {
        val text = SessionEntry.UserMessage("whats on my calender", voice = true).modelText
        assertTrue(text.startsWith("[Voice chat:") && text.endsWith("\n\nwhats on my calender"))
        assertEquals("hi", SessionEntry.UserMessage("hi").modelText)
    }
}
