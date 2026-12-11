package kinuvo.server.knowledge

import kinuvo.testing.testClock

import kinuvo.testing.testToday

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.reflect
import kinuvo.harness.AgentDoc
import kinuvo.server.TestHome
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.protocol.reflection.ReflectionProposal
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*

val ReflectionFeedbackTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("feedback keeps twenty and only reaches its stage", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val home = TestHome()
            for (i in 0..20) home.docs.rememberReflectionReview(home.agent.id,
                ReflectionProposal("p$i", "knowledge", JsonObject(mapOf("title" to JsonPrimitive("Proposal $i"))), "Reason", "Source"), "Correction $i", true)
            home.docs.rememberReflectionReview(home.agent.id,
                ReflectionProposal("skill", "skill_manage", JsonObject(emptyMap()), "Reason", "Source"), "Skill correction", false)
            val stored = home.docs.read(home.agent.id, AgentDoc.ReflectionFeedback)
            assertEquals(20, Regex("proposalId").findAll(stored).count())
            assertFalse("\"p1\"" in stored)
            val model = scriptedModel { prompt, _ ->
                val text = prompt.messages.filterIsInstance<Message.User>().single().textContent()
                val stage = ReflectionStage.entries.single { "Perform only the ${it.name} stage" in text }
                assertEquals(stage == ReflectionStage.Knowledge, "Correction 20" in text)
                assertEquals(stage == ReflectionStage.Skills, "Skill correction" in text)
                flowOf(StreamFrame.End())
            }
            val knowledge = Knowledge({ kinuvo.server.store.MarkdownKnowledgeSource(kotlinx.io.files.Path(home.files.home, "vault")) },
                kinuvo.server.store.FileKnowledgeChangeLog(home.files.knowledgeChanges), clock = testClock)
            assertNull(Reflection(knowledge, home.docs, home.skills) { testToday() }.reflect(home.agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Review"))).error)
        }
    }
}
