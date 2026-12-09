package kinuvo.protocol.session

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlin.test.assertEquals

val TypedIdsTest by testSuite {
    test("ids encode as plain json strings") {
        assertEquals("\"main\"", ProtocolJson.encodeToString(AgentId("main")))
        assertEquals("\"s1\"", ProtocolJson.encodeToString(SessionId("s1")))
        assertEquals("\"r1\"", ProtocolJson.encodeToString(RunId("r1")))
        assertEquals("\"c1\"", ProtocolJson.encodeToString(ToolCallId("c1")))
        assertEquals(SessionId("s1"), ProtocolJson.decodeFromString<SessionId>("\"s1\""))
    }

    test("dtos keep their wire shape") {
        val info = SessionInfo(SessionId("s1"), AgentId("main"), "Title")
        val json = ProtocolJson.parseToJsonElement(ProtocolJson.encodeToString(info)).toString()
        assertEquals(true, json.contains("\"id\":\"s1\"") && json.contains("\"agentId\":\"main\""))
        assertEquals(info, ProtocolJson.decodeFromString<SessionInfo>("""{"id":"s1","agentId":"main","title":"Title"}"""))
        assertEquals("""{"type":"RUN_STARTED","runId":"r1"}""", ProtocolJson.encodeToString<AgentEvent>(AgentEvent.RunStarted(RunId("r1"))))
    }

    test("ids work as map keys") {
        val serializer = MapSerializer(SessionId.serializer(), Int.serializer())
        assertEquals("""{"s1":1}""", ProtocolJson.encodeToString(serializer, mapOf(SessionId("s1") to 1)))
    }
}
