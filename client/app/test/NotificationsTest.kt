package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.*

import kotlin.test.assertEquals
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

val NotificationsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("reaches every notifier even when one fails") {
        val seen = mutableListOf<Notice>()
        val notice = Notice.RunFinished(AgentId("main"), SessionId("s1"))
        Notifications(listOf(Notifier { error("no vibrator") }, Notifier { seen += it })).post(notice)
        assertEquals(listOf<Notice>(notice), seen)
    }
}
