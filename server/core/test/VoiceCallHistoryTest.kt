package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.session.*
import kotlin.test.*
import kinuvo.harness.builtin.activeHistory

val VoiceCallHistoryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("expands call turns in model history after delegation") {
        val task = SessionEntry.UserMessage("task", voice = true)
        val reply = SessionEntry.AssistantMessage("done")
        val call = SessionEntry.VoiceCall("call", listOf(VoiceTurn(true, "hello"), VoiceTurn(false, "hi")), 1, 20)
        assertEquals(listOf(task, reply, SessionEntry.UserMessage("hello", voice = true), SessionEntry.AssistantMessage("hi")), listOf(task, reply, call).activeHistory())
    }
}
