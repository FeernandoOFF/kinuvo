package kinuvo.harness.builtin

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelChoice
import kinuvo.harness.ModelClient
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelRequest
import kinuvo.harness.ModelSelection
import kinuvo.harness.ModelUsage
import kinuvo.harness.ReflectionStep
import kinuvo.harness.ReflectionTurn
import kinuvo.harness.ToolGate
import kinuvo.harness.ToolProvider
import kinuvo.harness.ToolSpec
import kinuvo.harness.ToolTurn
import kinuvo.harness.builtin.knowledge.STAGE_ITERATIONS
import kinuvo.harness.builtin.knowledge.runReflection
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.usage.RequestMetrics
import kinuvo.testing.fixedSources
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Plays [respond] for each request, recording them. */
private class Scripted(private val respond: (Int, ModelRequest) -> List<ModelEvent>) : ModelClient {
    val requests = mutableListOf<ModelRequest>()
    override suspend fun models() = emptyList<ModelInfo>()
    override fun stream(request: ModelRequest): Flow<ModelEvent> {
        requests += request
        return flowOf(*respond(requests.size - 1, request).toTypedArray())
    }
}

private class StageTools(private val search: Boolean = false, private val result: (SessionEntry.ToolCall) -> SessionEntry.ToolResult) : ToolProvider, ToolGate {
    val called = mutableListOf<String>()
    override val tools = listOf(ToolSpec("memory", "Memory", Json.parseToJsonElement("""{"type":"object"}""").jsonObject, search = search))
    override val advertised get() = tools
    override suspend fun invoke(call: SessionEntry.ToolCall, turn: ToolTurn): SessionEntry.ToolResult {
        called += call.args
        return result(call)
    }
}

private class Turn(private val tools: StageTools, override val stages: List<String> = listOf("Memory")) : ReflectionTurn {
    val errors = mutableListOf<String>()
    val metrics = mutableListOf<RequestMetrics>()
    override suspend fun prepare(stage: String) = ReflectionStep("Review $stage", tools, tools)
    override fun failed(message: String) { errors += message }
    override fun measured(metrics: RequestMetrics) { this.metrics += metrics }
}

private val agent = Agent(AgentId("reflect"), "Reflect", AgentConfig(provider = "utility", model = "small", reasoning = "low"))

private fun choice(client: ModelClient) = ModelChoice(agent, ModelSelection(agent.config, null), client)
private fun call(id: String, args: String) = ModelEvent.ToolCall(id, "memory", args)
private val done = ModelEvent.Finished(FinishReason.Stop, ModelUsage(10, 2))
private val calling = ModelEvent.Finished(FinishReason.ToolCalls)

private suspend fun reflect(turn: ReflectionTurn, client: ModelClient) = runReflection(turn, choice(client), SessionId("s"), null, fixedSources())

val ReflectionLoopTest by testSuite(testConfig = TestConfig.testScope(true)) {
    for (complete in listOf(false, true)) {
        test("a length finish reports truncation after complete calls, complete $complete") {
            val tools = StageTools { SessionEntry.ToolResult(it.id, it.name, "saved") }
            val turn = Turn(tools)
            val client = Scripted { _, _ ->
                listOfNotNull(call("c1", "{}").takeIf { complete }, ModelEvent.Finished(FinishReason.Length))
            }
            reflect(turn, client)

            assertEquals(1, client.requests.size)
            assertEquals(if (complete) listOf("{}") else emptyList(), tools.called)
            assertTrue("truncated" in turn.errors.single())
            assertEquals(listOf(false), turn.metrics.map { it.success })
        }
    }

    test("a stage runs calls through its gate and sends them back with the reasoning") {
        val tools = StageTools { SessionEntry.ToolResult(it.id, it.name, "saved") }
        val turn = Turn(tools)
        val client = Scripted { index, _ ->
            if (index == 0) listOf(ModelEvent.Reasoning("why", "r1", "sealed"), call("c1", """{"content":"tea"}"""), calling)
            else listOf(ModelEvent.TextDelta("Done."), done)
        }
        reflect(turn, client)
        assertEquals(emptyList(), turn.errors)
        assertEquals(listOf("""{"content":"tea"}"""), tools.called)
        val (first, second) = client.requests
        assertEquals("small", first.model)
        assertEquals("", first.instructions)
        assertEquals(listOf(SessionEntry.UserMessage("Review Memory")), first.history)
        assertEquals(listOf("memory"), first.tools.map { it.name })
        val sent = second.history.drop(1)
        assertEquals("sealed", assertIs<SessionEntry.Reasoning>(sent[0]).encrypted)
        assertEquals("c1", assertIs<SessionEntry.ToolCall>(sent[1]).id.value)
        assertEquals("saved", assertIs<SessionEntry.ToolResult>(sent[2]).output)
        assertEquals(2, turn.metrics.size)
        assertTrue(turn.metrics.all { it.kind == RequestKind.Reflection && it.provider == "utility" && it.model == "small" && it.reasoning == "low" && it.success })
        assertEquals(10, turn.metrics.last().inputTokens)
    }

    test("a canonically repeated failure is answered by the loop and stops the stage") {
        val tools = StageTools { SessionEntry.ToolResult(it.id, it.name, "missing", isError = true) }
        val turn = Turn(tools)
        val client = Scripted { index, _ ->
            listOf(call("c$index", if (index % 2 == 0) """{"a":1,"b":2}""" else """{"b":2,"a":1}"""), calling)
        }
        reflect(turn, client)
        assertEquals(3, client.requests.size)
        assertEquals(1, tools.called.size)
        assertEquals("missing", turn.errors.first())
        assertEquals(2, turn.errors.count { "This exact call already failed" in it })
        assertEquals("Stopped: the model kept repeating a tool call that failed", turn.errors.last())
    }

    test("a stage that never answers stops at its limit and the next stage still runs") {
        val tools = StageTools { SessionEntry.ToolResult(it.id, it.name, "ok") }
        val turn = Turn(tools, listOf("Memory", "Skills"))
        val client = Scripted { index, request ->
            if ("Skills" in (request.history.first() as SessionEntry.UserMessage).text) listOf(done)
            else listOf(call("c$index", """{"n":$index}"""), calling)
        }
        reflect(turn, client)
        assertEquals(listOf("Memory stopped at the iteration limit"), turn.errors)
        assertEquals(STAGE_ITERATIONS / 2 + 1, client.requests.size)
    }

    test("a failed request is the stage's error and is measured as failed") {
        val turn = Turn(StageTools { error("Not called") })
        reflect(turn, Scripted { _, _ -> listOf(ModelEvent.Failed(ModelError.Quota("Out of credits"))) })
        assertEquals(listOf("Out of credits"), turn.errors)
        assertEquals(listOf(false), turn.metrics.map { it.success })
    }

    test("a similar search makes the next request answer without tools") {
        val tools = StageTools(search = true) { SessionEntry.ToolResult(it.id, it.name, "found") }
        val turn = Turn(tools)
        val client = Scripted { index, _ ->
            when (index) {
                0 -> listOf(call("c0", """{"query":"tea preferences user"}"""), calling)
                1 -> listOf(call("c1", """{"query":"user tea preferences"}"""), calling)
                else -> listOf(ModelEvent.TextDelta("Nothing to save."), done)
            }
        }
        reflect(turn, client)
        assertEquals(emptyList(), turn.errors)
        assertEquals(1, tools.called.size)
        val last = client.requests.last()
        assertEquals(emptyList(), last.tools)
        assertEquals(SessionEntry.Context(ANSWER_NOW), last.history.last())
        assertEquals(SEARCHED, (last.history[last.history.size - 2] as SessionEntry.ToolResult).output)
    }
}
