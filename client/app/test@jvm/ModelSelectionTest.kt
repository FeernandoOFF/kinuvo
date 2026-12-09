package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.agent.*

import kinuvo.protocol.agent.*
import kinuvo.protocol.model.*
import kinuvo.protocol.session.*
import kotlin.test.*

val ModelSelectionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("selection uses provider and model specific reasoning") {
        val defaults = AgentSettings("same-id", "high", "default", "none", provider = "first")
        val model = ModelInfo("same-id", reasoning = listOf("low"), defaultReasoning = "low")
        val settings = SessionSettings(approvals = "strict").select("second", model, defaults)
        assertEquals("second", settings.provider)
        assertEquals("low", settings.reasoning)
        assertEquals("strict", settings.approvals)
        assertEquals("none", ModelInfo("plain", reasoning = emptyList()).reasoningFor("high"))
        assertEquals("high", ModelInfo("custom").reasoningFor("high"))
    }

    test("valid agent and session effort wins over catalog default") {
        val model = ModelInfo("model", reasoning = listOf("low", "medium", "high"), defaultReasoning = "medium")
        val defaults = AgentSettings("model", "high", "default", "none")
        assertEquals("high", model.reasoningFor(defaults.reasoning))
        assertEquals("high", SessionSettings().select("codex", model, defaults).reasoning)
        assertEquals("low", SessionSettings(reasoning = "low").select("codex", model, defaults).reasoning)
        assertEquals("medium", model.reasoningFor("unsupported"))
        assertEquals("medium", model.copy(reasoning = null).reasoningFor(""))
        assertEquals("low", model.copy(defaultReasoning = "unsupported").reasoningFor("unsupported"))
        assertEquals("none", model.copy(reasoning = emptyList()).reasoningFor("high"))
        assertEquals("high", model.copy(reasoning = null).reasoningFor("high"))
    }
}
