package kinuvo.server.tools

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.server.AgentRun
import kinuvo.testing.harness.*

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.server.plugin.PluginTools
import kinuvo.server.plugin.ownedBy
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.harness.builtin.AgentRun
import kinuvo.server.ApprovalPolicy
import kinuvo.server.Approvals
import kinuvo.server.ApprovalBroker
import kinuvo.server.Broker
import kinuvo.server.TestHome
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.approval.approval
import kinuvo.protocol.approval.questions
import kinuvo.protocol.approval.QuestionKind
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class AskUserToolTestFixture {
    val home = TestHome()
    val tool = PluginTools(listOf(AskUserTool())).ownedBy(PluginInstanceId("kinuvo.core")).tools.single()
    val form = """{"title":"Trip","questions":[
        {"id":"city","label":"Where?","kind":"single","options":["Rome","Oslo"]},
        {"id":"extras","label":"Extras","kind":"multi","options":["Bike","Car"],"default":["Bike"]},
        {"id":"note","label":"Anything else?","kind":"long_text"}]}"""

    fun questions(json: String) = AskUserTool.questions(Json.parseToJsonElement(json).jsonObject)
}

val AskUserToolTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AskUserToolTestFixture() } asContextForEach {
        test("parses and checks the form") {
            with(it) {
                val q = questions(form)
                assertEquals(listOf(QuestionKind.Single, QuestionKind.Multi, QuestionKind.LongText), q.map { it.kind })
                assertEquals(listOf("Bike"), q[1].default)
                assertFailsWith<IllegalArgumentException> { questions("""{"questions":[]}""") }
                assertFailsWith<IllegalArgumentException> { questions("""{"questions":[{"id":"a","label":"A","kind":"single"}]}""") }
                assertFailsWith<IllegalArgumentException> { questions("""{"questions":[{"id":"a","label":"A","kind":"multi","options":["x"],"default":["y"]}]}""") }
                assertFailsWith<IllegalArgumentException> { questions("""{"questions":[{"id":"a","label":"A"},{"id":"a","label":"B"}]}""") }
            }
        }

        test("result keeps lists for multi and drops blanks") {
            with(it) {
                val q = questions(form)
                assertEquals("""{"city":"Oslo","extras":["Bike","Car"]}""", AskUserTool.result(q, mapOf("city" to listOf("Oslo"), "extras" to listOf("Bike", "Car"), "note" to listOf(""))))
                assertEquals("The user skipped the questions.", AskUserTool.result(q, null))
            }
        }

        test("forms still honor identity based deny rules", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val agent = home.agent
                    home.trustRules.update(agent.id) { it.copy(deny = kinuvo.protocol.approval.DenyRules(tools = listOf(tool.identity!!.key))) }
                    kotlin.test.assertIs<kinuvo.server.Verdict.Block>(ApprovalPolicy(agent, home.trustRules).decide(tool, form))
                }
            }
        }

        test("run waits for the answers without an approval", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val model = scriptedModel { prompt, _ ->
                        val history = prompt.messages
                        if (history.toolResults.isEmpty()) flowOf(StreamFrame.ToolCallComplete("c1", tool.descriptor.name, form), StreamFrame.End())
                        else flowOf(StreamFrame.TextDelta("thanks"), StreamFrame.End())
                    }
                    val agent = home.agent.copy(config = home.agent.config.copy(approvals = "strict"))
                    val questions = Broker<Map<String, List<String>>?>()
                    val runner = AgentRun(agent, home.store, model, listOf(tool), approvals = Approvals(ApprovalPolicy(agent, home.trustRules), ApprovalBroker()), questions = questions)
                    val session = home.store.createSession(agent.id, "").id
                    val asked = Channel<AgentEvent>(Channel.UNLIMITED)
                    val job = launch { runner.run(session, "plan a trip").collect { if (it.questions != null || it.approval != null) asked.send(it) } }
                    val event = asked.receive().questions!!
                    assertEquals("Trip", event.title)
                    assertTrue(questions.respond(event.id, mapOf("city" to listOf("Rome"))))
                    job.join()
                    assertEquals("""{"city":"Rome"}""", home.store.entries(agent.id, session).filterIsInstance<SessionEntry.ToolResult>().single().output)
                }
            }
        }
    }
}
