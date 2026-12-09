package kinuvo.protocol.mcp

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kotlin.test.*
import kotlinx.serialization.json.*

val McpAppProtocolTest by testSuite {
    test("app result round trips and old entries still decode") {
        val ref = McpAppRef("weather", "ui://weather/app", "hash")
        val result = SessionEntry.ToolResult(ToolCallId("call"), "weather", "sunny", app = ref,
            appResult = buildJsonObject { put("structuredContent", buildJsonObject { put("temperature", 12) }) })
        assertEquals(result, ProtocolJson.decodeFromString<SessionEntry>(ProtocolJson.encodeToString<SessionEntry>(result)))
        val old = SessionEntry.ToolResult(ToolCallId("call"), "weather", "sunny")
        assertNull((ProtocolJson.decodeFromString<SessionEntry>(ProtocolJson.encodeToString<SessionEntry>(old)) as SessionEntry.ToolResult).app)
        val request = McpAppToolRequest(McpAppRequest(AgentId("agent"), SessionId("session"), ToolCallId("call")), "refresh")
        assertEquals(request, ProtocolJson.decodeFromString<McpAppToolRequest>(ProtocolJson.encodeToString(request)))
    }
}
