package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.VoiceTurn
import kinuvo.server.plugin.VoiceMessage
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val VoiceContextTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("seeds context with roles and latest summary") {
        val context = voiceContext("Ada", listOf(
            SessionEntry.Compaction("old"),
            SessionEntry.UserMessage("hello"),
            SessionEntry.AssistantMessage("hi"),
            SessionEntry.Compaction("latest"),
            SessionEntry.UserMessage(" ")
        ))
        assertEquals(listOf(VoiceMessage(true, "hello"), VoiceMessage(false, "hi")), context.history)
        assertTrue(context.instructions.contains("Ada"))
        assertTrue(context.instructions.contains("Delegate"))
        assertTrue(context.instructions.contains("acknowledge the request aloud before delegating"))
        assertTrue(context.instructions.contains("short spoken updates"))
        assertTrue(context.instructions.contains("never by voice"))
        assertTrue(context.instructions.contains("when results come back"))
        assertTrue(context.instructions.contains("latest"))
        assertFalse(context.instructions.contains("old"))
    }

    test("the model is told its name and never to claim to be chat gpt") {
        val instructions = voiceContext("Ada", emptyList()).instructions
        assertTrue(instructions.contains("Your name is Ada."))
        assertTrue(instructions.contains("Never say you are ChatGPT, OpenAI's assistant, or an AI from OpenAI"))
        assertTrue(instructions.contains("if asked who you are, say you are Ada"))
    }

    test("bounds context by count message size and total size") {
        val short = voiceContext("Ada", (0..50).map { SessionEntry.UserMessage("$it") })
        assertEquals(40, short.history.size)
        assertEquals("11", short.history.first().text)
        val large = voiceContext("Ada", (0..50).map { SessionEntry.AssistantMessage("x".repeat(3_000)) })
        assertEquals(12, large.history.size)
        assertTrue(large.history.all { !it.user && it.text.length == 2_000 })
        assertEquals(24_000, large.history.sumOf { it.text.length })
    }

    test("a calls recorded turns seed later calls") {
        val turns = listOf(VoiceTurn(true, "hello"), VoiceTurn(false, "hi"))
        assertEquals(turns.map { VoiceMessage(it.user, it.text) }, voiceContext("Agent", listOf(SessionEntry.VoiceCall("c", turns, 0, 0))).history)
    }
}
