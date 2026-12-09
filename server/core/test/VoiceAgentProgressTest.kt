package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.AgentProgress
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.serialization.json.JsonNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val VoiceAgentProgressTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("native ignores tool output") {
        val updates = NativeVoiceProgress()
        assertTrue(updates.update(AgentEvent.ToolCallResult(ToolCallId("call"), "raw output", false)).isEmpty())
    }

    test("snapshots deduplicate requests and text without inventing approval decisions") {
        val updates = VoiceAgentProgress(ExecutionSnapshot(SessionId("s")))
        val waiting = ExecutionSnapshot(SessionId("s"), ExecutionPhase.RequiresAction,
            messages = listOf(ExecutionMessage("m", "assistant", "Checking")),
            pending = listOf(PendingInteraction.HarnessApproval(InteractionId("r"), "Agent action", null, emptyList())))
        assertEquals(2, updates.update(waiting).size)
        assertTrue(updates.update(waiting).isEmpty())
        assertEquals(listOf(AgentProgress.ApprovalResolved(null)), updates.update(waiting.copy(pending = emptyList())))
    }

    test("the latest message waits until superseded") {
        val updates = VoiceAgentProgress(ExecutionSnapshot(SessionId("s")))
        val streaming = ExecutionSnapshot(SessionId("s"), ExecutionPhase.Running, messages = listOf(ExecutionMessage("m", "assistant", "Che")))
        assertTrue(updates.update(streaming).isEmpty())
        assertTrue(updates.update(streaming.copy(messages = listOf(ExecutionMessage("m", "assistant", "Checking the build")))).isEmpty())
        val next = streaming.copy(messages = listOf(ExecutionMessage("m", "assistant", "Checking the build"), ExecutionMessage("n", "assistant", "Done")))
        assertEquals(listOf<AgentProgress>(AgentProgress.Text("Checking the build")), updates.update(next))
        assertTrue(updates.update(next).isEmpty())
    }

    test("native reports messages only once work follows") {
        val updates = NativeVoiceProgress()
        assertTrue(updates.update(AgentEvent.TextMessageEnd("m", "Let me run the tests")).isEmpty())
        assertEquals(listOf<AgentProgress>(AgentProgress.Text("Let me run the tests")), updates.update(AgentEvent.ToolCallStart(ToolCallId("t"), "shell", "{}")))
        assertTrue(updates.update(AgentEvent.TextMessageEnd("r", "All green")).isEmpty(), "The reply is not progress")
        assertEquals(listOf<AgentProgress>(AgentProgress.ApprovalResolved(false)), updates.update(AgentEvent.InteractionResolved(InteractionId("call"), false)))
    }
}
