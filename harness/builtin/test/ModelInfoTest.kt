package kinuvo.harness.builtin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import kinuvo.protocol.model.ModelInfo
import kotlin.test.*

val ModelInfoTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("resolved metadata controls the client capabilities and context") {
        val text = ModelInfo("text", reasoning = emptyList(), input = listOf("text"), tools = false, context = 8192)
            .llModel(LLMProvider.OpenAI, listOf(LLMCapability.OpenAIEndpoint.Responses))
        assertEquals(8192L, text.contextLength)
        assertFalse(text.supports(LLMCapability.Tools))
        assertFalse(text.supports(LLMCapability.Thinking))
        assertFalse(text.supports(LLMCapability.Vision.Image))
        assertTrue(text.supports(LLMCapability.OpenAIEndpoint.Responses))
        val multimodal = ModelInfo("vision", reasoning = listOf("high"), input = listOf("text", "image", "file"), tools = true).llModel(LLMProvider.OpenAI)
        assertTrue(multimodal.supports(LLMCapability.Thinking))
        assertTrue(multimodal.supports(LLMCapability.Vision.Image))
        assertTrue(multimodal.supports(LLMCapability.Document))
    }
}
