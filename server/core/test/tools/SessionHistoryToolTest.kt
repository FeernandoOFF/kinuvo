package kinuvo.server.tools

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

val SessionHistoryToolTest by testSuite {
    val tool = SessionHistoryTool {
        listOf(
            SessionEntry.Started("instructions"),
            SessionEntry.UserMessage("list files"),
            SessionEntry.ToolCall(ToolCallId("c"), "shell", """{"command":"ls"}"""),
            SessionEntry.ToolResult(ToolCallId("c"), "shell", "a.txt"),
            SessionEntry.AssistantMessage("One file."),
        )
    }

    test("reads items by Session position") {
        val out = tool.execute(buildJsonObject { put("from", 2); put("to", 4) })
        assertEquals("[#2 tool]\nCommand: ls\nExit: ok\na.txt\n[#4 assistant]\nOne file.", out)
        assertTrue("#1" in tool.execute(buildJsonObject { put("from", 0) }))
    }

    test("reports empty ranges and rejects bad ones") {
        assertEquals("No items at #9-#12.", tool.execute(buildJsonObject { put("from", 9); put("to", 12) }))
        assertFailsWith<IllegalArgumentException> { tool.execute(buildJsonObject { put("from", 3); put("to", 1) }) }
    }

    test("reads only since the last Context break, pairing calls across the range") {
        val log = SessionHistoryTool {
            listOf(
                SessionEntry.UserMessage("old"),
                SessionEntry.ContextBreak(),
                SessionEntry.ToolCall(ToolCallId("c"), "shell", """{"command":"ls"}"""),
                SessionEntry.ToolResult(ToolCallId("c"), "shell", "a.txt"),
            )
        }
        assertEquals("[#2 tool]\nCommand: ls\nExit: ok\na.txt", log.execute(buildJsonObject { put("from", 0); put("to", 2) }))
    }
}
