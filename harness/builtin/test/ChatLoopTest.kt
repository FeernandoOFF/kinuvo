package kinuvo.harness.builtin

import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelClient
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelRequest
import kinuvo.harness.ModelUsage
import kinuvo.harness.ModelProfile
import kinuvo.harness.SessionStorage
import kinuvo.harness.ToolGate
import kinuvo.harness.ToolProvider
import kinuvo.harness.ToolSpec
import kinuvo.harness.ToolTurn
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.model.ModelTier
import kinuvo.harness.SCREENSHOT_PREFIX
import kinuvo.harness.RoutineTurn
import kinuvo.protocol.routine.Routine
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.Attachment
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.usage.RequestKind
import kinuvo.testing.fixedSources
import kinuvo.testing.harness.scriptedModel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A [ModelClient] that plays one scripted response per request, recording each request. */
private class ScriptedClient(private vararg val responses: () -> Flow<ModelEvent>) : ModelClient {
    val requests = mutableListOf<ModelRequest>()
    override suspend fun models() = emptyList<ModelInfo>()
    override fun stream(request: ModelRequest): Flow<ModelEvent> {
        requests += request
        return responses[requests.size - 1]()
    }
}

private class MemoryStore : SessionStorage {
    val log = mutableListOf<SessionEntry>()
    override suspend fun entries(agentId: AgentId, sessionId: SessionId) = log.toList()
    override suspend fun append(agentId: AgentId, sessionId: SessionId, entry: SessionEntry) { log += entry }
}

/** Runs every call through [result], counting it against the Tool-call budget as the real gate does. */
private class Tools(private val result: (SessionEntry.ToolCall) -> SessionEntry.ToolResult) : ToolProvider, ToolGate {
    val called = mutableListOf<String>()
    override val tools = listOf(ToolSpec("read", "Read a file", Json.parseToJsonElement("""{"type":"object","properties":{"path":{"type":"string"}}}""").jsonObject))
    override val advertised get() = tools
    override suspend fun invoke(call: SessionEntry.ToolCall, turn: ToolTurn): SessionEntry.ToolResult {
        called += call.id.value
        turn.executedCalls++
        turn.emit(AgentEvent.ToolCallStart(call.id, call.name, call.args, call.identity))
        return result(call)
    }
}

private val agent = Agent(AgentId("loop"), "Loop", AgentConfig(provider = "scripted-provider", model = "scripted"))
private val session = SessionId("s")

private fun call(id: String, path: String) = ModelEvent.ToolCall(id, "read", """{"path":"$path"}""")
private fun stop(usage: ModelUsage? = null) = ModelEvent.Finished(FinishReason.Stop, usage)
private fun calls(usage: ModelUsage? = null) = ModelEvent.Finished(FinishReason.ToolCalls, usage)

private fun run(client: ScriptedClient, store: MemoryStore, tools: Tools, profile: ModelProfile = ModelProfile.of(ModelTier.Frontier), steering: suspend () -> List<SessionEntry> = { emptyList() }) =
    AgentRun(agent, store, scriptedModel { _, _ -> error("The loop must use its ModelClient") }, tools, tools, fixedSources(), client = client, profile = profile)
        .run(session, "go", runId = RunId("run"), steering = steering)

/** A Routine that reports its closing reply, unless the reply says there is nothing to report. */
private class FakeRoutine : RoutineTurn {
    override val routine: Routine get() = error("Unused")
    override val ref = RoutineRef("daily", "Daily")
    override var outcome: SessionEntry.Outcome? = null
    override val skipped = mutableListOf<String>()
    val decided = mutableListOf<String>()
    val notified = mutableListOf<SessionEntry.Outcome>()
    override fun message(prompt: String) = "Routine Daily: $prompt"
    override fun decide(reply: String) { decided += reply; outcome = SessionEntry.Outcome(report = reply != "Nothing new", summary = reply) }
    override suspend fun notify(outcome: SessionEntry.Outcome) { notified += outcome }
}

private fun routineRun(client: ScriptedClient, store: MemoryStore, tools: Tools, routine: FakeRoutine) =
    AgentRun(agent, store, scriptedModel { _, _ -> error("The loop must use its ModelClient") }, tools, tools, fixedSources(), routine = routine, client = client)
        .run(session, "check the inbox", runId = RunId("run"))

private fun ok(call: SessionEntry.ToolCall) = SessionEntry.ToolResult(call.id, call.name, "contents of ${call.args}")

val ChatLoopTest by testSuite(testConfig = TestConfig.testScope(true)) {
    for (tier in listOf(ModelTier.Micro, ModelTier.Small)) {
        for (error in listOf(ModelError.Auth("Invalid credentials"), ModelError.Quota("Billing limit reached"), ModelError.Failed("Bad request"))) {
            for (finalAnswer in listOf(false, true)) {
                test("$tier surfaces ${error::class.simpleName} without retrying, final answer $finalAnswer") {
                    val store = MemoryStore()
                    val client = ScriptedClient({ flowOf(ModelEvent.Failed(error)) })
                    val profile = ModelProfile.of(tier).let { if (finalAnswer) it.copy(maxSteps = 0) else it }
                    val events = run(client, store, Tools(::ok), profile).toList()

                    assertEquals(error.message, assertIs<AgentEvent.RunError>(events.last()).message)
                    assertEquals(1, client.requests.size)
                    assertEquals(listOf(false), store.log.filterIsInstance<SessionEntry.Measurement>().map { it.metrics.success })
                }
            }
        }

        for (output in listOf(ModelEvent.TextDelta("Partial reply"), ModelEvent.ReasoningDelta("Thinking"))) {
            test("$tier does not retry a transient failure after ${output::class.simpleName}") {
                val store = MemoryStore()
                val error = ModelError.Unavailable("Connection reset")
                val client = ScriptedClient({ flowOf(output, ModelEvent.Failed(error)) })
                val events = run(client, store, Tools(::ok), ModelProfile.of(tier)).toList()

                assertEquals(error.message, assertIs<AgentEvent.RunError>(events.last()).message)
                assertEquals(1, client.requests.size)
                if (output is ModelEvent.TextDelta) {
                    assertEquals(listOf(output.text), events.filterIsInstance<AgentEvent.TextMessageContent>().map { it.delta })
                    assertEquals("${output.text}\n\n[interrupted]", store.log.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
                }
            }
        }

        for (error in listOf(ModelError.Unavailable("Service unavailable"), ModelError.RateLimited("Too many requests"))) {
            test("$tier falls back without tools for ${error::class.simpleName} before output") {
                val store = MemoryStore()
                val client = ScriptedClient(
                    { flowOf(ModelEvent.Failed(error)) },
                    { flowOf(ModelEvent.TextDelta("Answer"), stop()) },
                )
                val events = run(client, store, Tools(::ok), ModelProfile.of(tier)).toList()

                assertIs<AgentEvent.RunFinished>(events.last())
                assertEquals(2, client.requests.size)
                assertEquals(listOf("read"), client.requests.first().tools.map { it.name })
                assertEquals(emptyList(), client.requests.last().tools)
                assertEquals(ANSWER_NOW, assertIs<SessionEntry.Context>(client.requests.last().history.last()).content)
                assertEquals(listOf(false, true), store.log.filterIsInstance<SessionEntry.Measurement>().map { it.metrics.success })
            }
        }
    }

    for (complete in listOf(false, true)) {
        test("a length finish reports truncation after executing complete calls, complete $complete") {
            val store = MemoryStore()
            val tools = Tools(::ok)
            var requests = 0
            val model = scriptedModel { _, _ ->
                requests++
                flow {
                    if (complete) emit(StreamFrame.ToolCallDelta("a", "read", """{"path":"one"}""", 0))
                    emit(StreamFrame.ToolCallDelta("cut", "read", "{\"path\":", 1))
                    emit(StreamFrame.End("length", ResponseMetaInfo.Empty))
                }
            }
            val events = AgentRun(agent, store, model, tools, tools, fixedSources()).run(session, "go", runId = RunId("run")).toList()

            val error = assertIs<AgentEvent.RunError>(events.last())
            assertTrue("truncated" in error.message && "length limit" in error.message && "unfinished" in error.message)
            assertEquals(1, requests)
            assertEquals(if (complete) listOf("a") else emptyList(), tools.called)
            assertEquals(tools.called, store.log.filterIsInstance<SessionEntry.ToolCall>().map { it.id.value })
            assertEquals(tools.called, events.filterIsInstance<AgentEvent.ToolCallResult>().map { it.toolCallId.value })
            assertTrue(store.log.filterIsInstance<SessionEntry.ToolResult>().none { it.isError })
            assertEquals(listOf(false), store.log.filterIsInstance<SessionEntry.Measurement>().map { it.metrics.success })
        }
    }

    test("a length finish after text ends with truncation rather than a successful turn") {
        val store = MemoryStore()
        val client = ScriptedClient({ flowOf(ModelEvent.TextDelta("Cut off"), ModelEvent.Finished(FinishReason.Length)) })
        val events = run(client, store, Tools(::ok), ModelProfile.of(ModelTier.Small)).toList()

        assertTrue("truncated" in assertIs<AgentEvent.RunError>(events.last()).message)
        assertEquals(1, client.requests.size)
        assertEquals("Cut off\n\n[interrupted]", store.log.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
    }

    test("a multi-tool turn runs each call in order and sends every result back") {
        val store = MemoryStore()
        val tools = Tools(::ok)
        val client = ScriptedClient(
            { flowOf(call("a", "one"), call("b", "two"), calls()) },
            { flowOf(call("c", "three"), calls()) },
            { flowOf(ModelEvent.TextDelta("Read "), ModelEvent.TextDelta("all three"), stop()) },
        )
        val events = run(client, store, tools).toList()

        assertIs<AgentEvent.RunFinished>(events.last())
        assertEquals(listOf("a", "b", "c"), tools.called)
        assertEquals(listOf("a", "b", "c"), events.filterIsInstance<AgentEvent.ToolCallResult>().map { it.toolCallId.value })
        assertEquals(3, client.requests.size)
        val last = client.requests.last().history
        assertEquals(listOf("a", "b", "c"), last.filterIsInstance<SessionEntry.ToolResult>().map { it.id.value })
        assertEquals(listOf("read"), client.requests.first().tools.map { it.name })
        // Each call is logged before its result, and results before the next request.
        val log = store.log.filter { it is SessionEntry.ToolCall || it is SessionEntry.ToolResult }.map { "${it::class.simpleName}:${(it as? SessionEntry.ToolCall)?.id?.value ?: (it as SessionEntry.ToolResult).id.value}" }
        assertEquals(listOf("ToolCall:a", "ToolCall:b", "ToolResult:a", "ToolResult:b", "ToolCall:c", "ToolResult:c"), log)
        assertEquals("Read all three", store.log.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
        assertEquals("Read all three", events.filterIsInstance<AgentEvent.TextMessageEnd>().single().text)
    }

    test("a tool error goes back to the model, and repeating the failed call is refused") {
        val store = MemoryStore()
        val tools = Tools { SessionEntry.ToolResult(it.id, it.name, "No such file", isError = true) }
        val client = ScriptedClient(
            { flowOf(call("a", "missing"), calls()) },
            { flowOf(call("b", "missing"), calls()) },
            { flowOf(ModelEvent.TextDelta("It doesn't exist"), stop()) },
        )
        val events = run(client, store, tools).toList()

        assertIs<AgentEvent.RunFinished>(events.last())
        assertEquals(listOf("a"), tools.called)
        val results = store.log.filterIsInstance<SessionEntry.ToolResult>()
        assertEquals("No such file", results[0].output)
        assertTrue(results[1].isError && "already failed" in results[1].output)
        assertEquals(listOf(true, true), client.requests.last().history.filterIsInstance<SessionEntry.ToolResult>().map { it.isError })
    }

    test("a steer joins the turn before its next model request") {
        val store = MemoryStore()
        val tools = Tools(::ok)
        var steered = false
        val client = ScriptedClient(
            { flowOf(call("a", "one"), calls()) },
            { flowOf(ModelEvent.TextDelta("Adjusted"), stop()) },
        )
        run(client, store, tools, steering = { if (tools.called.isNotEmpty() && !steered) listOf(SessionEntry.UserMessage("also check two")).also { steered = true } else emptyList() }).toList()

        assertTrue(client.requests.first().history.none { it is SessionEntry.UserMessage && it.text == "also check two" })
        assertEquals("also check two", (client.requests.last().history.last() as SessionEntry.UserMessage).text)
    }

    test("cancelling mid-stream keeps the partial reply and answers the turn's calls") {
        val store = MemoryStore()
        val tools = Tools(::ok)
        val client = ScriptedClient({ flow { emit(call("a", "one")); emit(ModelEvent.TextDelta("Halfway")); awaitCancellation() } })
        run(client, store, tools).first { it is AgentEvent.TextMessageContent }

        assertEquals("Halfway\n\n[interrupted]", store.log.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
        val result = store.log.filterIsInstance<SessionEntry.ToolResult>().single()
        assertEquals("a", result.id.value)
        assertTrue(result.isError)
        assertEquals(emptyList(), tools.called)
        assertEquals(listOf(false), store.log.filterIsInstance<SessionEntry.Measurement>().map { it.metrics.success })
    }

    for ((name, error) in listOf("quota" to ModelError.Quota("You exceeded your current quota"), "rate limit" to ModelError.RateLimited("Too many requests"))) {
        test("a $name failure ends the turn with its message, without another request") {
            val store = MemoryStore()
            val client = ScriptedClient({ flowOf(ModelEvent.TextDelta("Let me"), ModelEvent.Failed(error)) })
            val events = run(client, store, Tools(::ok)).toList()

            assertEquals(error.message, assertIs<AgentEvent.RunError>(events.last()).message)
            assertEquals(1, client.requests.size)
            assertEquals("Let me\n\n[interrupted]", store.log.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
            assertEquals(listOf(false), store.log.filterIsInstance<SessionEntry.Measurement>().map { it.metrics.success })
        }
    }

    test("images a text-only model is not sent don't count towards Compaction") {
        val store = MemoryStore()
        store.log += SessionEntry.UserMessage("look at the screen")
        repeat(3) { n ->
            store.log += SessionEntry.ToolCall(ToolCallId("shot-$n"), "read", "{}")
            store.log += SessionEntry.ToolResult(ToolCallId("shot-$n"), "read", "Screen $n", attachments = listOf(Attachment("shot-$n", "${SCREENSHOT_PREFIX}$n.png", "image/png", 100)))
        }
        store.log += SessionEntry.AssistantMessage("Seen")
        val textOnly = scriptedModel { _, _ -> error("The loop must use its ModelClient") }.copy(attachments = null)
        val small = agent.copy(config = agent.config.copy(compactAtTokens = 2_000))
        val client = ScriptedClient({ flowOf(ModelEvent.TextDelta("Fine"), stop()) })
        val events = AgentRun(small, store, textOnly, Tools(::ok), Tools(::ok), fixedSources(), client = client).run(session, "go", runId = RunId("run")).toList()

        assertIs<AgentEvent.RunFinished>(events.last())
        assertEquals(1, client.requests.size)
        assertTrue(store.log.none { it is SessionEntry.Compaction })
    }

    test("a Routine gathers its message, works through its tools, decides from the closing reply and delivers") {
        val store = MemoryStore()
        val tools = Tools(::ok)
        val routine = FakeRoutine()
        val client = ScriptedClient(
            { flowOf(call("a", "inbox"), calls()) },
            { flowOf(ModelEvent.TextDelta("Two new invoices"), stop()) },
        )
        val events = routineRun(client, store, tools, routine).toList()

        assertIs<AgentEvent.RunFinished>(events.last())
        val gathered = client.requests.first().history.filterIsInstance<SessionEntry.UserMessage>().single()
        assertEquals("Routine Daily: check the inbox", gathered.text)
        assertEquals(RoutineRef("daily", "Daily"), gathered.routine)
        assertEquals(listOf("a"), tools.called)
        assertEquals(listOf("Two new invoices"), routine.decided)
        val outcome = SessionEntry.Outcome(report = true, summary = "Two new invoices")
        assertEquals(outcome, store.log.last())
        assertEquals(listOf(outcome), routine.notified)
    }

    test("a quiet Routine run logs its outcome without notifying") {
        val store = MemoryStore()
        val routine = FakeRoutine()
        routineRun(ScriptedClient({ flowOf(ModelEvent.TextDelta("Nothing new"), stop()) }), store, Tools(::ok), routine).toList()

        assertEquals(SessionEntry.Outcome(report = false, summary = "Nothing new"), store.log.last())
        assertEquals(emptyList(), routine.notified)
    }

    test("a Routine whose model fails decides nothing and delivers nothing") {
        val store = MemoryStore()
        val routine = FakeRoutine()
        val events = routineRun(ScriptedClient({ flowOf(ModelEvent.Failed(ModelError.Unavailable("Service unavailable"))) }), store, Tools(::ok), routine).toList()

        assertEquals("Service unavailable", assertIs<AgentEvent.RunError>(events.last()).message)
        assertEquals(emptyList(), routine.decided)
        assertTrue(store.log.none { it is SessionEntry.Outcome })
    }

    test("each request's usage is measured once, with its provider and model") {
        val store = MemoryStore()
        val client = ScriptedClient(
            { flowOf(call("a", "one"), calls(ModelUsage(inputTokens = 120, outputTokens = 8, totalTokens = 128))) },
            { flowOf(ModelEvent.TextDelta("Done"), stop(ModelUsage(inputTokens = 150, outputTokens = 3))) },
        )
        run(client, store, Tools(::ok)).toList()

        val metrics = store.log.filterIsInstance<SessionEntry.Measurement>().map { it.metrics }
        assertEquals(listOf(120 to 8, 150 to 3), metrics.map { it.inputTokens to it.outputTokens })
        assertTrue(metrics.all { it.success && it.kind == RequestKind.Chat && it.provider == "scripted-provider" && it.model == "scripted" })
        assertTrue(metrics.all { it.firstTokenMs != null })
    }
}
