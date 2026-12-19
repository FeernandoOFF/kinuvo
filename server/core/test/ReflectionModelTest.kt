package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.execution.PolicyScope
import kinuvo.protocol.approval.DenyRules
import kinuvo.harness.AgentDoc
import kinuvo.harness.AgentConfig
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.builtin.*
import kinuvo.server.store.ReflectionConfig
import kinuvo.protocol.tool.ToolNames
import kinuvo.testing.harness.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.model.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.session.*
import kinuvo.protocol.tool.*
import kotlinx.coroutines.flow.flowOf
import kotlin.test.*
import kinuvo.server.providers.ModelProvider

val ReflectionModelTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("Session ceilings filter Reflection tools and deny unattended approvals", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            var requests = 0
            val provider = object : TestModelProvider {
                override val id = "test"
                override suspend fun models() = listOf(ModelInfo("tools"))
                override fun model(config: AgentConfig) = scriptedModel { prompt, tools ->
                    requests++
                    if (prompt.messages.toolResults.isEmpty()) flowOf(
                        StreamFrame.ToolCallComplete("memory", tools.single().name,
                            """{"action":"add","target":"memory","content":"Remember this"}"""), StreamFrame.End(),
                    ) else {
                        assertTrue(prompt.messages.toolResults.single().output.contains("cannot approve"))
                        flowOf(StreamFrame.End())
                    }
                }
            }
            val fixture = RuntimeFixture(providers = listOf(provider))
            val harness = fixture.runtime()
            try {
                val agent = fixture.agent.copy(config = fixture.agent.config.copy(tools = listOf(ToolNames.MEMORY)))
                val session = harness.store.createSession(agent.id, "")
                val entries = listOf(SessionEntry.UserMessage("Remember this"))
                for (ceiling in listOf(
                    PolicyCeiling(DenyRules(tools = listOf("memory")), "full"),
                    PolicyCeiling(tolerance = "full", scopes = listOf(PolicyScope(names = setOf("web_fetch")))),
                    PolicyCeiling(tolerance = "strict"),
                    PolicyCeiling(tolerance = "full", mandatoryAsk = true),
                    PolicyCeiling(tolerance = "full", scopes = listOf(PolicyScope(ask = setOf("memory")))),
                )) {
                    harness.log.append(agent.id, session.id, SessionEntry.Settings(SessionSettings(policyCeiling = ceiling)))
                    val result = harness.reflect(agent, session.id, entries)
                    assertEquals(0, result.memory)
                    assertTrue(harness.log.pending(session.id).isEmpty())
                }
                assertEquals(6, requests)
                assertEquals("", harness.docs.read(agent.id, AgentDoc.Memory))
            } finally { harness.close() }
        }
    }

    test("configured default and unavailable models use fresh prompts", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val configs = mutableListOf<AgentConfig>()
            var unavailable = false
            val provider = object : TestModelProvider {
                override val id = "test"
                override suspend fun models() = listOf(ModelInfo("tools"), ModelInfo("small"), ModelInfo("custom"))
                override suspend fun availability(model: String) = if (unavailable) CapabilityState.unavailable("offline") else CapabilityState()
                override fun model(config: AgentConfig): AgentModel {
                    configs += config
                    return scriptedModel { prompt, _ ->
                        assertEquals(1, prompt.messages.size)
                        val review = prompt.messages.filterIsInstance<Message.User>().single().textContent()
                        assertTrue(DEFAULT_REFLECTION_PROMPT in review)
                        assertTrue("[assistant-1] Assistant: Use examples" in review)
                        assertFalse("parent-only" in review)
                        flowOf(StreamFrame.End())
                    }
                }
            }
            val fixture = RuntimeFixture(providers = listOf(provider, object : TestModelProvider by provider { override val id = "other" }))
            val harness = fixture.runtime()
            try {
                val agent = fixture.agent.copy(config = fixture.agent.config.copy(tools = listOf(ToolNames.MEMORY)))
                val session = harness.store.createSession(agent.id, "parent-only")
                val entries = listOf(SessionEntry.UserMessage("My preference"), SessionEntry.AssistantMessage("Use examples"), SessionEntry.UserMessage("Yes"))
                for ((setting, expected) in listOf(
                    ReflectionConfig() to "tools",
                    ReflectionConfig("test") to "tools",
                    ReflectionConfig("test", "custom") to "custom",
                    ReflectionConfig("other", "custom") to "custom",
                    ReflectionConfig("missing", "custom") to "tools",
                    ReflectionConfig("test", "missing") to "tools",
                )) {
                    fixture.reflectionConfig = setting
                    val result = harness.reflect(agent, session.id, entries)
                    assertNull(result.error)
                    assertEquals(if (setting.provider == "other") "other" else "test", configs.last().provider)
                    assertEquals(expected, configs.last().model)
                    assertEquals(expected, result.measurements.single().model)
                }
                unavailable = true
                fixture.reflectionConfig = ReflectionConfig("test", "custom")
                assertNull(harness.reflect(agent, session.id, entries).error)
                assertEquals("tools", configs.last().model)
                harness.configure(agent, session.id, SessionSettings(model = "custom", reasoning = "high"))
                val fallback = harness.reflect(agent, session.id, entries)
                assertNull(fallback.error)
                assertEquals("custom", fallback.measurements.single().model)
                assertEquals("high", fallback.measurements.single().reasoning)
            } finally { harness.close() }
        }
    }

    test("a Hidden Session's Reflection runs only on its pinned model, an open one's on the utility model", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val configs = mutableListOf<AgentConfig>()
            val provider = object : TestModelProvider {
                override val id = "test"
                override suspend fun models() = listOf(ModelInfo("tools"), ModelInfo("small"), ModelInfo("custom"))
                override fun model(config: AgentConfig): AgentModel {
                    configs += config
                    return scriptedModel { _, _ -> flowOf(StreamFrame.End()) }
                }
            }
            val fixture = RuntimeFixture(providers = listOf(provider))
            val harness = fixture.runtime()
            try {
                val agent = fixture.agent.copy(config = fixture.agent.config.copy(tools = listOf(ToolNames.MEMORY)))
                fixture.reflectionConfig = ReflectionConfig("test", "small")
                val entries = listOf(SessionEntry.UserMessage("My preference"), SessionEntry.AssistantMessage("Use examples"))
                val open = harness.store.createSession(agent.id, "")
                assertNull(harness.reflect(agent, open.id, entries).error)
                assertEquals("small", configs.last().model)
                val hidden = harness.store.createSession(agent.id, "")
                harness.store.append(agent.id, hidden.id, SessionEntry.Settings(SessionSettings(model = "custom", provider = "test")))
                harness.store.append(agent.id, hidden.id, SessionEntry.Details(hidden = true))
                assertNull(harness.reflect(agent, hidden.id, entries).error)
                assertEquals("custom", configs.last().model)
            } finally { harness.close() }
        }
    }
}
