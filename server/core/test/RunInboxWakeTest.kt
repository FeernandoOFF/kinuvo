package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val RunInboxWakeTest by testSuite {
    test("taking a wake clears it alone, so one offered meanwhile is kept") {
        val inbox = RunInbox<String, String>(kinuvo.server.testInboxJournal())
        val agent = AgentId("agent")
        val session = SessionId("session")
        inbox.offerWake(agent, session, "first")
        assertEquals("first", inbox.takeWake(session))
        inbox.offerWake(agent, session, "second")
        assertTrue(inbox.hasWake(session))
        assertEquals("second", inbox.takeWake(session))
        assertNull(inbox.takeWake(session))
    }
}
