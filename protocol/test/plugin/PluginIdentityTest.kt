package kinuvo.protocol.plugin

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlin.test.*

val PluginIdentityTest by testSuite {
    test("identities are unambiguous and round trip with transcripts") {
        val first = ToolIdentity(PluginInstanceId("example.plugin", "a/b"), "c")
        val second = ToolIdentity(PluginInstanceId("example.plugin", "a"), "b/c")
        assertNotEquals(first.key, second.key)
        assertEquals("tool:example.plugin/a%2Fb/c", first.key)
        val entry = SessionEntry.ToolCall(ToolCallId("call"), "model_alias", "{}", first)
        assertEquals(entry, ProtocolJson.decodeFromString(SessionEntry.serializer(), ProtocolJson.encodeToString(SessionEntry.serializer(), entry)))
        val event = AgentEvent.InteractionRequested(PendingInteraction.Approval(InteractionId("approval"), ToolCallId("call"), "model_alias", "{}", identity = first))
        assertEquals(event, ProtocolJson.decodeFromString(AgentEvent.serializer(), ProtocolJson.encodeToString(AgentEvent.serializer(), event)))
    }
}
