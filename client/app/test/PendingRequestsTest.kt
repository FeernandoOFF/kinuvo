package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.session.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.execution.ExecutionKind
import kinuvo.protocol.agent.AgentId
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class PendingRequestsTestFixture {
    val approval = PendingInteraction.Approval(InteractionId("a1"), ToolCallId("c1"), "shell", """{"command":"ls"}""", trustHint = "ls", reason = "Lists files")
    val form = PendingInteraction.Questions(InteractionId("q1"), ToolCallId("c2"), "Deploy?", listOf(Question("env", "Environment")))
    val takeover = PendingInteraction.Questions(InteractionId("q2"), ToolCallId("c3"), "Take over Browser: Sign in.", listOf(Question("note", "Note")))
    val external = PendingInteraction.HarnessApproval(InteractionId("p1"), "Allow edit?", null, emptyList())
    val connect = PendingInteraction.Connect(InteractionId("x1"), ToolCallId("c4"), AgentId("main"), "linear", site = "linear.app")

    fun state(live: LiveState = LiveState(running = true), prompts: List<PendingInteraction> = emptyList(), vararg calls: SessionEntry.ToolCall) =
        ChatState(items = SessionData(AgentId("main"), entries = calls.toList(), live = live).items, pending = live.pending + prompts)
}

val PendingRequestsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { PendingRequestsTestFixture() } asContextForEach {
        test("empty when nothing waits") {
            with(it) {
                assertTrue(state().requests.isEmpty())
                assertTrue(state(calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c1"), "shell", "{}"))).requests.isEmpty())
            }
        }

        test("approval carries what the card needs") {
            with(it) {
                val request = assertIs<PendingRequest.Approval>(state(LiveState(running = true, pending = listOf(approval)), calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c1"), "shell", "{}"))).requests.single())
                assertEquals(InteractionId("a1"), request.id)
                assertEquals(approval, request.event)
                assertEquals("ls", request.event.trustHint)
            }
        }

        test("questions are a form") {
            with(it) {
                val request = assertIs<PendingRequest.Questions>(state(LiveState(running = true, pending = listOf(form)), calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c2"), "ask_user", "{}"))).requests.single())
                assertEquals(InteractionId("q1"), request.id)
                assertEquals(form, request.asked)
            }
        }

        test("takeover is not questions") {
            with(it) {
                val request = assertIs<PendingRequest.Takeover>(
                    state(LiveState(running = true, pending = listOf(takeover)), calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c3"), "request_takeover", """{"reason":"Sign in"}"""))).requests.single(),
                )
                assertEquals(InteractionId("q2"), request.id)
                assertEquals("Sign in", request.reason)
                assertEquals(takeover, request.asked)
            }
        }

        test("external prompts wrap the harness prompt") {
            with(it) {
                assertEquals(listOf(PendingRequest.External(external)), state(prompts = listOf(external)).requests)
            }
        }

        test("connect is native not external") {
            with(it) {
                val request = assertIs<PendingRequest.Connect>(
                    state(LiveState(running = true, pending = listOf(connect)), calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c4"), "mcp_login", "{}"))).requests.single(),
                )
                assertEquals(InteractionId("x1"), request.id)
                assertEquals(connect, request.asked)
            }
        }

        test("external sessions keep kinuvo requests in the composer") {
            with(it) {
                val state = ChatState(
                    agent = AgentInfo(AgentId("external"), "External", "", executionKind = ExecutionKind.Acp),
                    pending = listOf(approval, form, external),
                )
                assertTrue(state.external)
                assertEquals(listOf(PendingRequest.Approval(approval), PendingRequest.Questions(form), PendingRequest.External(external)), state.requests)
                assertEquals(listOf(external), state.prompts)
            }
        }

        test("several wait in transcript order then external") {
            with(it) {
                val requests = state(
                    LiveState(running = true, pending = listOf(approval, form)),
                    listOf(external),
                    SessionEntry.ToolCall(ToolCallId("c2"), "ask_user", "{}"),
                    SessionEntry.ToolCall(ToolCallId("c1"), "shell", "{}"),
                ).requests
                assertEquals(listOf("q1", "a1", "p1").map(::InteractionId), requests.map { it.id })
            }
        }

        test("live requests without a call item still appear") {
            with(it) {
                val requests = state(LiveState(running = true, pending = listOf(approval, form))).requests
                assertEquals(listOf(PendingRequest.Approval(approval), PendingRequest.Questions(form)), requests)
            }
        }

        test("a call with a result does not wait") {
            with(it) {
                val calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c1"), "shell", "{}"), SessionEntry.ToolResult(ToolCallId("c1"), "shell", "ok"))
                val items = SessionData(AgentId("main"), entries = calls.toList()).items
                assertTrue(ChatState(items = items).requests.isEmpty())
            }
        }

        test("takeover reason is only a string argument") {
            with(it) {
                fun reason(args: String) = assertIs<PendingRequest.Takeover>(
                    state(LiveState(running = true, pending = listOf(takeover)), calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c3"), "request_takeover", args))).requests.single(),
                ).reason
                assertEquals(null, reason("{}"))
                assertEquals(null, reason("not json"))
                assertEquals(null, reason("""{"reason":5}"""))
                assertEquals(null, reason("""{"reason":null}"""))
                assertEquals("Sign in", reason("""{"reason":"Sign in"}"""))
            }
        }

        test("approval and takeover keep transcript order") {
            with(it) {
                val requests = state(
                    LiveState(running = true, pending = listOf(approval, takeover)),
                    calls = arrayOf(SessionEntry.ToolCall(ToolCallId("c3"), "request_takeover", "{}"), SessionEntry.ToolCall(ToolCallId("c1"), "shell", "{}")),
                ).requests
                assertEquals(listOf("q2", "a1").map(::InteractionId), requests.map { it.id })
                assertIs<PendingRequest.Takeover>(requests.first())
            }
        }
    }
}
