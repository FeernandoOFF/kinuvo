package kinuvo.server.knowledge

import kinuvo.testing.testClock

import kinuvo.testing.testToday

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.reflect
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.server.TestHome
import kinuvo.server.skills.load
import kinuvo.server.store.FileKnowledgeChangeLog
import kinuvo.server.store.MarkdownKnowledgeSource
import kinuvo.testing.harness.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import kotlinx.serialization.json.*
import kotlin.test.*

private class ReflectionLearningTestFixture {
    val home = TestHome()
    var conventions = "Keep project Notes."
    val knowledge = Knowledge({ MarkdownKnowledgeSource(Path(home.files.home, "vault")) }, FileKnowledgeChangeLog(home.files.knowledgeChanges),
        conventions = { conventions }, updateConventions = { _, _, content -> conventions = content }, clock = testClock)
    val reflection = Reflection(knowledge, home.docs, home.skills) { testToday() }
    fun args(value: String) = Json.parseToJsonElement(value).jsonObject
    fun proposal() = ReflectionProposal("p", "knowledge", args("""{"action":"create","type":"place","title":"Dublin"}"""),
        "A place", "User mentioned Dublin", scope = knowledge.scope())
    fun alias(tool: String) = tool
    fun model(calls: List<Pair<String, JsonObject>>) = scriptedModel { prompt, tools ->
        if (prompt.messages.toolResults.isNotEmpty()) flowOf(StreamFrame.End()) else {
            val text = prompt.messages.filterIsInstance<Message.User>().single().textContent()
            assertFalse("Perform only the Memory stage" in text)
            assertTrue("review-note" in text)
            flowOf(*calls.mapIndexed { i, (tool, args) ->
                assertTrue(tools.any { it.name == alias(tool) })
                StreamFrame.ToolCallComplete("call-$i", alias(tool), args.toString())
            }.toTypedArray(), StreamFrame.End())
        }
    }
    suspend fun review(proposal: ReflectionProposal, note: String, approve: Boolean, calls: List<Pair<String, JsonObject>>) =
        reflection.reflect(home.agent, model(calls), SessionId("s1"), listOf(SessionEntry.UserMessage("Dublin is a city")),
            review = ReflectionRevision(proposal, note, approve))

    fun JsonObject.requireContent() = getValue("content").jsonPrimitive.content
}

val ReflectionLearningTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ReflectionLearningTestFixture() } asContextForEach {
        test("lasting knowledge correction stages conventions and preserves knowledge", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val result = review(proposal(), "Don't make Notes for cities", false, listOf(
                        "reflection_feedback" to args("""{"lasting":true}"""),
                        "conventions" to args("""{"action":"edit","content":"Keep project Notes. Cities stay in their project Notes.","reason":"How the user organizes places","evidence":"review-note"}"""),
                    ))
                    val draft = result.proposals.single()
                    assertEquals("conventions", draft.tool)
                    assertEquals("Keep project Notes.", draft.conventionsBefore)
                    assertEquals("Keep project Notes.", conventions)
                    assertNull(knowledge.find("Dublin"))
                    knowledge.saveConventionsReviewed(draft.scope!!, draft.conventionsBefore!!, draft.args.requireContent())
                    assertEquals("Keep project Notes. Cities stay in their project Notes.", conventions)
                }
            }
        }

        test("noted approval stages both revision and lasting conventions", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val result = review(proposal(), "Keep cities in project Notes", true, listOf(
                        "reflection_feedback" to args("""{"lasting":true}"""),
                        "knowledge" to args("""{"action":"create","type":"project","title":"Visit Dublin","append":"Dublin is the destination","reason":"Keep the trip","evidence":"proposal review-note"}"""),
                        "conventions" to args("""{"action":"edit","content":"Keep project Notes. Cities stay in project Notes.","reason":"Organize cities by project","evidence":"review-note"}"""),
                    ))
                    assertEquals(setOf("knowledge", "conventions"), result.proposals.map { it.tool }.toSet())
                    assertNull(knowledge.find("Visit Dublin"))
                    assertEquals("Keep project Notes.", conventions)
                }
            }
        }

        test("conventions can be revised with a one off note", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val proposal = proposal().copy(tool = "conventions", scope = knowledge.provider(), conventionsBefore = conventions,
                        args = args("""{"action":"edit","content":"Project Notes."}"""))
                    val result = review(proposal, "Keep the first sentence too", true, listOf(
                        "reflection_feedback" to args("""{"lasting":false}"""),
                        "conventions" to args("""{"action":"edit","content":"Keep project Notes. Cities stay in project Notes.","reason":"Preserve existing wording","evidence":"review-note"}"""),
                    ))
                    assertEquals("conventions", result.proposals.single().tool)
                    assertEquals("Keep project Notes.", conventions)
                }
            }
        }

        test("lasting skill correction uses the reviewed skill", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val before = "---\nname: release\ndescription: Release checks\n---\nRun checks.\n"
                    home.skills.save(home.agent, ConfigScope.Agent, "release", before)
                    val content = before + "Check signing before publishing.\n"
                    val proposal = ReflectionProposal("skill", "skill_manage", buildJsonObject {
                        put("action", "edit"); put("name", "release"); put("content", before + "Publish.\n")
                    }, "Release flow", "Successful checks", skillBefore = before)
                    val result = review(proposal, "Always check signing first", false, listOf(
                        "reflection_feedback" to args("""{"lasting":true}"""),
                        "skill_manage" to buildJsonObject {
                            put("action", "edit"); put("name", "release"); put("content", content)
                            put("reason", "Signing is a prerequisite"); put("evidence", "review-note")
                        },
                    ))
                    assertEquals(before, home.skills.content(home.skills.load(home.agent).single { it.name == "release" }))
                    assertEquals(content, result.proposals.single().args.requireContent())
                    assertEquals(before, result.proposals.single().skillBefore)
                }
            }
        }

        test("one off rejection produces no drafts and missing classification fails", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertTrue(review(proposal(), "wrong date", false, listOf("reflection_feedback" to args("""{"lasting":false}"""))).proposals.isEmpty())
                    assertFailsWith<IllegalStateException> { review(proposal(), "wrong date", true, emptyList()) }
                }
            }
        }

        test("rejected knowledge cannot be reproposed and stale conventions cannot be overwritten", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertFailsWith<IllegalStateException> {
                        review(proposal(), "Don't make city Notes", false, listOf(
                            "reflection_feedback" to args("""{"lasting":true}"""),
                            "knowledge" to args("""{"action":"create","type":"place","title":"Dublin","reason":"Place","evidence":"review-note"}"""),
                        ))
                    }
                    assertNull(knowledge.find("Dublin"))
                    assertFailsWith<IllegalStateException> { knowledge.saveConventionsReviewed(knowledge.provider(), "Old", "Replacement") }
                    assertFailsWith<IllegalStateException> { knowledge.saveConventionsReviewed("other", conventions, "Replacement") }
                    assertEquals("Keep project Notes.", conventions)
                }
            }
        }
    }
}
