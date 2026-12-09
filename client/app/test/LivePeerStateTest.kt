package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.session.advancedTo
import kinuvo.protocol.voice.LivePeerState
import kotlin.test.assertEquals

val LivePeerStateTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("failed and closed are final") {
        for (next in LivePeerState.entries) {
            assertEquals(LivePeerState.Failed, LivePeerState.Failed.advancedTo(next))
            assertEquals(LivePeerState.Closed, LivePeerState.Closed.advancedTo(next))
        }
    }
}
