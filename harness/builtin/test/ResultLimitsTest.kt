package kinuvo.harness.builtin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import ai.koog.prompt.message.MessagePart
import kinuvo.testing.harness.scriptedModel
import kinuvo.protocol.model.ModelTier
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.*
import kinuvo.harness.limitResult
import kinuvo.harness.ResultLimits

val ResultLimitsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("tier budgets") {
        assertEquals(ResultLimits(614, 5), ResultLimits.of(ModelTier.Micro, 4096))
        assertEquals(6, ResultLimits.of(ModelTier.Micro, 8192).maxItems)
        assertEquals(400, ResultLimits.of(ModelTier.Micro, 1000).maxTokens)
        assertEquals(ResultLimits(1200, 8), ResultLimits.of(ModelTier.Small, 8000))
        assertEquals(ResultLimits(8000, 20), ResultLimits.of(ModelTier.Mid, 200000))
        assertEquals(ResultLimits(25000, null), ResultLimits.of(ModelTier.Frontier, 1000000))
        assertEquals(2457, ResultLimits.of(ModelTier.Frontier).maxTokens)
    }

    test("prompt limits preserve stored results", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val full = "HEAD" + "😀".repeat(4000) + "TAIL"
            val old = SessionEntry.ToolResult(ToolCallId("old"), "read_file", full, isError = true)
            val current = old.copy(id = ToolCallId("new"))
            val history = listOf(old, SessionEntry.UserMessage("continue"), current)
            val messages = SessionMessages(scriptedModel { _, _ -> emptyFlow() })
            val prompt = messages.limitedPrompt("", history, ResultLimits(400, 3), setOf("read_file"))
            val outputs = prompt.messages.flatMap { it.parts }.filterIsInstance<MessagePart.Tool.Result>().map { it.output }
            assertTrue(outputs[0].length < outputs[1].length)
            outputs.forEach { output ->
                assertTrue(output.startsWith("HEAD"))
                assertTrue(output.endsWith("TAIL"))
                assertTrue("chars omitted" in output && "offset/limit" in output)
                assertFalse(output.indices.any { output[it].isHighSurrogate() && (it + 1 == output.length || !output[it + 1].isLowSurrogate()) })
            }
            assertEquals(history, messages.entries(prompt.messages))
            assertEquals(full, old.output)
            val normal = "normal result"
            assertEquals(normal, normal.limitResult(25000, false) { it.length / 4 })
            var estimates = 0
            "x".repeat(200_000).limitResult(500, false) { estimates++; it.length / 4 }
            assertTrue(estimates <= 4)
        }
    }

    test("provider estimator controls text budget", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            var estimates = 0
            val model = scriptedModel { _, _ -> emptyFlow() }.copy(estimateTokens = { prompt, _ ->
                estimates++
                prompt.messages.sumOf { message -> message.parts.filterIsInstance<MessagePart.Text>().sumOf { it.text.length } }
            })
            val result = SessionEntry.ToolResult(ToolCallId("id"), "search", "HEAD" + "x".repeat(4000) + "TAIL")
            val prompt = SessionMessages(model).limitedPrompt("", listOf(result), ResultLimits(400, 3), emptySet())
            val output = prompt.messages.flatMap { it.parts }.filterIsInstance<MessagePart.Tool.Result>().single().output
            assertTrue(estimates > 1)
            assertTrue(output.length <= 400)
            assertFalse("offset/limit" in output)
        }
    }
}
