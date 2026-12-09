package kinuvo.app.agent

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.session.SessionStatus
import kotlin.test.assertEquals

val AvatarsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("waiting outranks running") {
        assertEquals(AvatarState.Idle, avatarState(emptyList()))
        assertEquals(AvatarState.Working, avatarState(listOf(SessionStatus.Idle, SessionStatus.Running)))
        assertEquals(AvatarState.NeedsYou, avatarState(listOf(SessionStatus.Running, SessionStatus.Waiting)))
    }
}
