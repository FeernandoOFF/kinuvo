package kinuvo.protocol.push

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.session.SessionId
import kotlin.test.*

val PushTest by testSuite {
    test("old messages have no actions") {
        val push = ProtocolJson.decodeFromString(PushMessage.serializer(), """{"title":"t","body":"b"}""")
        assertEquals(PushKind.Other, push.kind)
        assertNull(push.approvalId)
    }

    test("actions round trip") {
        for (kind in PushKind.entries) {
            val push = PushMessage("t", "b", AgentId("agent"), SessionId("session"), true, "server", kind, InteractionId("approval"))
            assertEquals(push, ProtocolJson.decodeFromString(PushMessage.serializer(), ProtocolJson.encodeToString(PushMessage.serializer(), push)))
        }
    }
}
