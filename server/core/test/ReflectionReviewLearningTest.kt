package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.AgentConfig
import kinuvo.harness.AgentDoc
import kinuvo.server.reflection.*
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.builtin.*
import kinuvo.server.store.ReflectionConfig
import kinuvo.protocol.tool.ToolNames
import kinuvo.testing.harness.*
import kinuvo.protocol.model.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.session.*
import kinuvo.protocol.tool.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.*
import kotlin.test.*
import kinuvo.server.providers.ModelProvider

val ReflectionReviewLearningTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("one off review notes use reflection model and keep twenty feedback entries", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val configs = mutableListOf<AgentConfig>()
            val provider = object : TestModelProvider {
                override val id = "test"
                override suspend fun models() = listOf(ModelInfo("tools"), ModelInfo("reflection"))
                override fun model(config: AgentConfig): AgentModel {
                    configs += config
                    return scriptedModel { prompt, tools ->
                        if (prompt.messages.toolResults.isEmpty()) flowOf(StreamFrame.ToolCallComplete("classification",
                            tools.single { "reflection_feedback" in it.name }.name, """{"lasting":false}"""), StreamFrame.End())
                        else flowOf(StreamFrame.End())
                    }
                }
            }
            val fixture = RuntimeFixture(providers = listOf(provider))
            fixture.reflectionConfig = ReflectionConfig("test", "reflection")
            val harness = fixture.runtime()
            val agent = fixture.agent.copy(config = fixture.agent.config.copy(tools = listOf(ToolNames.SKILLS)))
            val session = harness.newSession(agent).id
            val proposals = (0..20).map { ReflectionProposal("p$it", "skill_manage", buildJsonObject {
                put("action", "create"); put("name", "release-$it"); put("content", "Unapplied")
            }, "Release", "user-0") }
            harness.log.append(agent.id, session, SessionEntry.Reflection("r", 0, ReflectionResult(proposals = proposals)))
            val review = ReflectionReview(harness)
            for (proposal in proposals) review.respond(agent, session, proposal.id, false, "wrong date ${proposal.id}")
            val decisions = harness.store.entries(agent.id, session).filterIsInstance<SessionEntry.ReflectionReview>()
            assertEquals(21, decisions.size)
            assertEquals("wrong date p20", decisions.last().note)
            assertTrue(decisions.all { it.result!!.proposals.isEmpty() })
            val feedback = Json.parseToJsonElement(harness.docs.read(agent.id, AgentDoc.ReflectionFeedback)).jsonArray
            assertEquals(20, feedback.size)
            assertEquals("p1", feedback.first().jsonObject.getValue("proposalId").jsonPrimitive.content)
            assertTrue(configs.all { it.model == "reflection" })
            review.respond(agent, session, "p20", false, "wrong date p20")
            assertEquals(21, configs.size)
            assertFailsWith<IllegalStateException> { review.respond(agent, session, "p20", false, "different") }
            harness.close()
        }
    }
}
