package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.approval.InteractionId
import kinuvo.app.connection.*
import kinuvo.app.session.*
import kinuvo.app.agent.*

import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.usage.RequestMetrics
import kinuvo.protocol.reflection.ReflectionResult
import kinuvo.protocol.session.ToolCallId
import kotlin.test.assertEquals

private class ChatRowsTestFixture {
    fun tool(id: String, name: String = "shell", result: String? = "ok") = ChatItem.ToolCall(id, ToolCallId(id), name, "{}", result)

    fun metrics(id: String, at: Long = 0) = RequestMetrics(id, at, RequestKind.Chat, "codex", "model", "medium", 100)
}

val ChatRowsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("measurement only sessions have no chat rows") {
        val metrics = RequestMetrics("m1", 0, RequestKind.Chat, "codex", "model", "medium", 100)
        assertEquals(emptyList(), listOf(ChatItem.Measurement("m1", metrics)).rows())
    }

    testFixture { ChatRowsTestFixture() } asContextForEach {
        test("generated images stay outside collapsed steps") {
            with(it) {
                val rows = listOf(tool("before"), tool("image", "generate_image"), tool("after")).rows()
                assertEquals(listOf("before", "image", "after"), rows.map { it.key })
            }
        }

        test("measurements do not split tool groups") {
            with(it) {
                val items = listOf(tool("t1"), ChatItem.Measurement("m1", metrics("m1")), tool("t2"), ChatItem.Assistant("a1", "done"))
                val rows = items.rows()
                assertEquals(2, rows.size)
                assertEquals(listOf("t1", "t2"), (rows.first() as ChatRow.Steps).tools.map { it.id })
                assertEquals("a1", rows.last().key)
            }
        }

        test("statistics include reflection and deduplicate requests newest first") {
            with(it) {
                val first = metrics("first", 1)
                val last = metrics("last", 2).copy(kind = RequestKind.Reflection)
                val items = listOf(ChatItem.Measurement("m1", first), ChatItem.Measurement("m2", last), ChatItem.Reflection("r1", ReflectionResult(measurements = listOf(last))))
                assertEquals(listOf(last, first), items.requestMetrics())
            }
        }

        test("steps between messages group and pending calls stay out") {
            with(it) {
                val approval = PendingInteraction.Approval(InteractionId("a1"), ToolCallId("t4"), "shell", "{}")
                val items = listOf(
                    ChatItem.User("u1", "hi"),
                    ChatItem.Reasoning("r1", "hm"), tool("t1"), tool("t2"),
                    ChatItem.Assistant("a1", "done"),
                    tool("t3"), tool("t4", result = null).copy(approval = approval), tool("t5", "artifact", "{}"),
                )
                assertEquals(
                    listOf("u1", "steps:r1", "a1", "steps:t3", "t4", "t5"),
                    items.rows().map { if (it is ChatRow.Steps) "steps:${it.key}" else it.key },
                )
            }
        }

        test("repeated timed out waits show as one card") {
            with(it) {
                fun wait(id: String, timedOut: Boolean) = ChatItem.ToolCall(id, ToolCallId(id), "agents_wait", """{"session_ids":["c1"]}""", """{"children":[],"timed_out":$timedOut}""")
                val rows = listOf(wait("w1", true), wait("w2", true), wait("w3", false), wait("w4", true)).rows()
                assertEquals(listOf("w3", "w4"), rows.map { it.key })
            }
        }
    }
}
