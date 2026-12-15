package kinuvo.harness.builtin

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.buildStreamFrameFlow
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.AgentConfig
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelParameters
import kinuvo.harness.ModelRequest
import kinuvo.harness.ModelUsage
import kinuvo.harness.ToolSpec
import kinuvo.harness.builtin.plugin.ModelSource
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.session.SessionEntry
import kinuvo.testing.harness.scriptedModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A provider as Koog sees it: streams [frames] and records what it was asked. */
private class FakeProvider(private val frames: () -> Flow<StreamFrame>) : LLMClient() {
    val requests = mutableListOf<Triple<Prompt, LLModel, List<ToolDescriptor>>>()
    override fun llmProvider() = LLMProvider.OpenAI
    override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> {
        requests += Triple(prompt, model, tools)
        return frames()
    }
    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant = error("Unused")
    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = error("Unused")
    override fun close() {}
}

private fun client(provider: FakeProvider, failure: (Throwable) -> Throwable = { it }) =
    scriptedModel { _, _ -> error("Unused") }.copy(executor = koogExecutor(provider), failure = failure).modelClient()

private val request = ModelRequest("scripted", "Be brief.", listOf(SessionEntry.UserMessage("hi")))

private fun end(reason: String?, input: Int? = null, output: Int? = null) =
    StreamFrame.End(reason, ResponseMetaInfo(Instant.fromEpochMilliseconds(0), output?.let { (input ?: 0) + it }, input, output))

private data class ToolCallSequence(
    val name: String,
    val deltas: List<StreamFrame.ToolCallDelta>,
    val calls: List<ModelEvent.ToolCall>,
    val reason: String = "stop",
    val finish: FinishReason = FinishReason.ToolCalls,
    val withoutIndices: Boolean = false,
)

private val toolCallSequences = buildList {
    fun delta(id: String?, name: String?, args: String?, index: Int? = 0) = StreamFrame.ToolCallDelta(id, name, args, index)
    val echo = ModelEvent.ToolCall("c1", "echo", "{\"value\":1}")
    val time = ModelEvent.ToolCall("c2", "time", "{}")
    add(ToolCallSequence("split name", listOf(delta("c1", "get_", ""), delta(null, "weather", "{}")),
        listOf(ModelEvent.ToolCall("c1", "get_weather", "{}")), "tool_calls"))
    for (header in listOf(null, "")) {
        add(ToolCallSequence("truncated header $header", listOf(delta("c1", "echo", header)), emptyList(), "length", FinishReason.Length))
        add(ToolCallSequence("reused index after header $header", listOf(
            delta("c2", "time", header), delta("c1", "echo", echo.arguments),
        ), listOf(time, echo)))
        for (reason in listOf("stop", "tool_calls")) {
            add(ToolCallSequence("parallel headers $header then $reason", listOf(
                delta("c1", "echo", header), delta("c2", "time", header, 1),
                delta(null, null, "{\"value\":", 0), delta(null, null, "{", 1),
                delta(null, null, "1}", 0), delta(null, null, "}", 1),
            ), listOf(echo, time), reason))
        }
    }
    for (args in listOf(null, "", "{}")) {
        add(ToolCallSequence("zero arguments $args", listOf(
            delta("c1", "time", args), delta("c2", "time", args, 1),
        ), listOf(time.copy(id = "c1"), time)))
    }
    for (args in listOf("{\"value\":", "{\"value\":\"cut", "[]", "null")) {
        for (reason in listOf("stop", "length")) {
            add(ToolCallSequence("invalid arguments $args then $reason", listOf(delta("c1", "echo", args)), emptyList(), reason,
                if (reason == "length") FinishReason.Length else FinishReason.Stop))
        }
    }
    add(ToolCallSequence("identifier-free call", listOf(delta(null, "time", "{}")), listOf(time.copy(id = "generated")), withoutIndices = true))
    add(ToolCallSequence("parallel argument chunks", listOf(
        delta("c1", "echo", "{\"va"), delta("c2", "time", "{", 1),
        delta(null, null, "lue\":1}"), delta(null, null, "}", 1),
    ), listOf(echo, time)))
    for (index in listOf(0, 1)) {
        add(ToolCallSequence("explicit empty object then another call at index $index", listOf(
            delta("c2", "time", "{}"), delta("c1", "echo", echo.arguments, index),
        ), listOf(time, echo)))
    }
    add(ToolCallSequence("reused index with continuation by id", listOf(
        delta("c1", "echo", "{\"value\":"), delta("c2", "time", "{}"), delta("c1", null, "1}"),
    ), listOf(echo, time)))
    add(ToolCallSequence("id-only header", listOf(delta("c1", null, null), delta(null, "echo", echo.arguments)), listOf(echo)))
    add(ToolCallSequence("empty name before valid name", listOf(delta("c1", "", null), delta(null, "echo", echo.arguments)), listOf(echo)))
    add(ToolCallSequence("empty id before valid id", listOf(delta("", "echo", null), delta("c1", null, echo.arguments)), listOf(echo)))
    add(ToolCallSequence("empty identity fields in continuation", listOf(delta("c1", "echo", "{\"value\":"), delta("", "", "1}")), listOf(echo)))
    add(ToolCallSequence("missing name", listOf(delta("c1", "", "{}")), emptyList(), finish = FinishReason.Stop))
    add(ToolCallSequence("length preserves only complete arguments", listOf(
        delta("c1", "echo", echo.arguments), delta("c2", "time", null, 1),
    ), listOf(echo), "length", FinishReason.Length))
}

val KoogModelClientTest by testSuite(testConfig = TestConfig.testScope(true)) {
    for ((name, fragments, completion) in listOf(
        Triple("split name", listOf("get_", "weather"), null),
        Triple("split name followed by full completion", listOf("get_", "weather"), "get_weather"),
        Triple("single-fragment name", listOf("get_weather"), null),
    )) {
        test("tool names - $name") {
            val provider = FakeProvider { flow {
                for ((index, fragment) in fragments.withIndex()) {
                    emit(StreamFrame.ToolCallDelta(if (index == 0) "c1" else null, fragment,
                        if (index == fragments.lastIndex) "{}" else "", 0))
                }
                if (completion != null) emit(StreamFrame.ToolCallComplete("c1", completion, "{}", 0))
                emit(end("tool_calls"))
            } }
            assertEquals(listOf(ModelEvent.ToolCall("c1", "get_weather", "{}"), ModelEvent.Finished(FinishReason.ToolCalls)),
                client(provider).stream(request).toList())
        }
    }

    for (sequence in toolCallSequences) {
        test("Koog builder - ${sequence.name}") {
            var ended = false
            val provider = FakeProvider { buildStreamFrameFlow {
                for (delta in sequence.deltas) emitToolCallDelta(delta.id, delta.name, delta.content, delta.index)
                emitEnd(sequence.reason, end(sequence.reason).metaInfo)
            }.map { frame ->
                if (frame is StreamFrame.End) ended = true
                // The builder requires an initial index or ID; this provider omits indices on the wire.
                if (!sequence.withoutIndices) frame else when (frame) {
                    is StreamFrame.ToolCallDelta -> frame.copy(index = null)
                    is StreamFrame.ToolCallComplete -> frame.copy(index = null)
                    else -> frame
                }
            } }
            val events = mutableListOf<ModelEvent>()
            client(provider).stream(request).collect { event ->
                if (event is ModelEvent.ToolCall) assertTrue(ended)
                events += if (sequence.withoutIndices && event is ModelEvent.ToolCall) {
                    assertTrue(event.id.isNotBlank())
                    event.copy(id = "generated")
                } else event
            }
            assertEquals(sequence.calls + ModelEvent.Finished(sequence.finish), events)
        }
    }

    test("streams text deltas in order and finishes with usage") {
        val provider = FakeProvider { flowOf(StreamFrame.TextDelta("Hel"), StreamFrame.TextDelta("lo"), StreamFrame.TextComplete("Hello"), end("stop", 4, 2)) }
        assertEquals(listOf(ModelEvent.TextDelta("Hel"), ModelEvent.TextDelta("lo"), ModelEvent.Finished(FinishReason.Stop, ModelUsage(4, 2, 6))),
            client(provider).stream(request).toList())
    }

    test("passes each raw frame to the run's usage capture before the event it becomes") {
        val seen = mutableListOf<String>()
        val provider = FakeProvider { flowOf(StreamFrame.ToolCallDelta("call-1", "write", "{\"a\":", 0), StreamFrame.ToolCallDelta(null, null, "1}", 0), end(null)) }
        val capture = TokenUsageCapture().apply { recordFrame = { seen += "frame:${it::class.simpleName}" } }
        withContext(capture) { client(provider).stream(request).collect { seen += "event:${it::class.simpleName}" } }
        assertEquals(listOf("frame:ToolCallDelta", "frame:ToolCallDelta", "frame:End", "event:ToolCall", "event:Finished"), seen)
    }

    test("assembles tool calls streamed only in partial deltas") {
        val provider = FakeProvider { flowOf(
            StreamFrame.ToolCallDelta("call-1", "echo", "", 0),
            StreamFrame.ToolCallDelta(null, null, """{"value":""", 0),
            StreamFrame.ToolCallDelta("call-2", "time", "{}", 1),
            StreamFrame.ToolCallDelta(null, null, "\"hi\"}", 0),
            end(null),
        ) }
        assertEquals(listOf(
            ModelEvent.ToolCall("call-1", "echo", """{"value":"hi"}"""),
            ModelEvent.ToolCall("call-2", "time", "{}"),
            ModelEvent.Finished(FinishReason.ToolCalls),
        ), client(provider).stream(request).toList())
    }

    test("a completed tool call replaces its deltas instead of repeating them") {
        val provider = FakeProvider { flowOf(
            StreamFrame.ToolCallDelta("call-1", "echo", "{\"va", 0),
            StreamFrame.ToolCallDelta(null, null, "lue\":1}", 0),
            StreamFrame.ToolCallComplete("call-1", "echo", "{\"value\":1}", 0),
            StreamFrame.ReasoningComplete("r1", listOf("thinking"), null, "encrypted"),
            end("tool_calls"),
        ) }
        assertEquals(listOf(
            ModelEvent.Reasoning("thinking", "r1", "encrypted"),
            ModelEvent.ToolCall("call-1", "echo", "{\"value\":1}"),
            ModelEvent.Finished(FinishReason.ToolCalls),
        ), client(provider).stream(request).toList())
    }

    test("an identifier-free completed tool call replaces its deltas") {
        val provider = FakeProvider { flowOf(
            StreamFrame.ToolCallDelta(null, "echo", "{}", null),
            StreamFrame.ToolCallComplete(null, "echo", "{}", null),
            end("tool_calls"),
        ) }
        val events = client(provider).stream(request).toList()
        val call = events.filterIsInstance<ModelEvent.ToolCall>().single()
        assertTrue(call.id.isNotBlank())
        assertEquals(listOf(call.copy(name = "echo", arguments = "{}"), ModelEvent.Finished(FinishReason.ToolCalls)), events)
    }

    test("a length finish keeps complete calls but does not publish truncated arguments") {
        val provider = FakeProvider { flowOf(
            StreamFrame.ToolCallDelta("call-1", "echo", "{}", 0),
            StreamFrame.ToolCallDelta("call-2", "echo", "{\"value\":", 1),
            end("length", 4, 2),
        ) }
        assertEquals(listOf(
            ModelEvent.ToolCall("call-1", "echo", "{}"),
            ModelEvent.Finished(FinishReason.Length, ModelUsage(4, 2, 6)),
        ), client(provider).stream(request).toList())
    }

    test("a completed call with truncated arguments from Koog's stream builder is never published") {
        val provider = FakeProvider { buildStreamFrameFlow {
            emitToolCallDelta("call-1", "echo", "{\"value\":", 0)
            emitEnd("length", ResponseMetaInfo(Instant.fromEpochMilliseconds(0)))
        } }
        assertEquals(listOf(ModelEvent.Finished(FinishReason.Length)), client(provider).stream(request).toList())
    }

    test("interleaved parallel calls from Koog's stream builder are each emitted once, complete") {
        val provider = FakeProvider { buildStreamFrameFlow {
            emitToolCallDelta("call-1", "echo", "{\"va", 0)
            emitToolCallDelta("call-2", "time", "{", 1)
            emitToolCallDelta(null, null, "lue\":1}", 0)
            emitToolCallDelta(null, null, "}", 1)
            emitEnd("tool_calls", ResponseMetaInfo(Instant.fromEpochMilliseconds(0)))
        } }
        val calls = client(provider).stream(request).toList().filterIsInstance<ModelEvent.ToolCall>()
        assertEquals(setOf(ModelEvent.ToolCall("call-1", "echo", "{\"value\":1}"), ModelEvent.ToolCall("call-2", "time", "{}")), calls.toSet())
        assertEquals(2, calls.size)
    }

    test("pending tool arguments must be a complete JSON object regardless of finish reason") {
        for (arguments in listOf("{\"value\":", "{\"value\":\"cut", "[]", "null")) {
            val provider = FakeProvider { flowOf(
                StreamFrame.ToolCallDelta("call-1", "echo", arguments, 0),
                end("stop"),
            ) }
            assertEquals(listOf(ModelEvent.Finished(FinishReason.Stop)), client(provider).stream(request).toList(), arguments)
        }
    }

    test("header-first parallel calls from Koog's stream builder keep their identities and arguments") {
        for (content in listOf("", null)) {
            for (reason in listOf("stop", "tool_calls")) {
                val events = mutableListOf<ModelEvent>()
                val provider = FakeProvider { buildStreamFrameFlow {
                    emitToolCallDelta("call-1", "echo", content, 0)
                    emitToolCallDelta("call-2", "time", content, 1)
                    assertTrue(events.isEmpty())
                    emitToolCallDelta(null, null, "{\"value\":\"hi\"}", 0)
                    emitToolCallDelta(null, null, "{\"zone\":\"UTC\"}", 1)
                    emitEnd(reason, end(reason).metaInfo)
                } }
                client(provider).stream(request).collect { events += it }
                assertEquals(listOf(
                    ModelEvent.ToolCall("call-1", "echo", "{\"value\":\"hi\"}"),
                    ModelEvent.ToolCall("call-2", "time", "{\"zone\":\"UTC\"}"),
                    ModelEvent.Finished(FinishReason.ToolCalls),
                ), events, "content=$content, finish=$reason")
            }
        }
    }

    test("zero-argument calls from Koog's stream builder are each emitted once") {
        for (content in listOf("", null, "{}")) {
            val events = mutableListOf<ModelEvent>()
            val provider = FakeProvider { buildStreamFrameFlow {
                emitToolCallDelta("call-1", "time", content, 0)
                emitToolCallDelta("call-2", "time", content, 1)
                if (content != "{}") assertTrue(events.isEmpty())
                emitEnd("stop", end("stop").metaInfo)
            } }
            client(provider).stream(request).collect { events += it }
            assertEquals(listOf(
                ModelEvent.ToolCall("call-1", "time", "{}"),
                ModelEvent.ToolCall("call-2", "time", "{}"),
                ModelEvent.Finished(FinishReason.ToolCalls),
            ), events)
        }
    }

    test("a completion with empty identity fields uses the assembled ID and name") {
        val provider = FakeProvider { flowOf(
            StreamFrame.ToolCallDelta("call-1", "echo", "{}", 0),
            StreamFrame.ToolCallComplete("", "", "{}", 0),
            end("tool_calls"),
        ) }
        assertEquals(listOf(
            ModelEvent.ToolCall("call-1", "echo", "{}"),
            ModelEvent.Finished(FinishReason.ToolCalls),
        ), client(provider).stream(request).toList())
    }

    test("Koog's complete frame before a length finish does not publish truncated arguments") {
        val provider = FakeProvider { buildStreamFrameFlow {
            emitToolCallDelta("call-1", "echo", "{\"value\":", 0)
            emitEnd("length", end("length", 4, 2).metaInfo)
        } }
        assertEquals(listOf(ModelEvent.Finished(FinishReason.Length, ModelUsage(4, 2, 6))),
            client(provider).stream(request).toList())
    }

    test("Koog's premature complete frames preserve interleaved parallel calls") {
        val provider = FakeProvider { buildStreamFrameFlow {
            emitToolCallDelta("call-1", "echo", "{\"value\":", 0)
            emitToolCallDelta("call-2", "time", "{\"zone\":", 1)
            emitToolCallDelta(null, null, "\"hi", 0)
            emitToolCallDelta(null, null, "\"UTC", 1)
            emitToolCallDelta(null, null, "\"}", 0)
            emitToolCallDelta(null, null, "\"}", 1)
            emitEnd("tool_calls", end("tool_calls").metaInfo)
        } }
        assertEquals(listOf(
            ModelEvent.ToolCall("call-1", "echo", "{\"value\":\"hi\"}"),
            ModelEvent.ToolCall("call-2", "time", "{\"zone\":\"UTC\"}"),
            ModelEvent.Finished(FinishReason.ToolCalls),
        ), client(provider).stream(request).toList())
    }

    test("complete frames without deltas also require a JSON object") {
        for (arguments in listOf("{\"value\":", "{\"value\":\"cut", "[]", "null", "")) {
            val provider = FakeProvider { flowOf(
                StreamFrame.ToolCallComplete("call-1", "echo", arguments, 0),
                end("length"),
            ) }
            assertEquals(listOf(ModelEvent.Finished(FinishReason.Length)), client(provider).stream(request).toList(), arguments)
        }
    }

    test("completion arguments are used when the provider sends no argument deltas") {
        for (header in listOf(false, true)) {
            val provider = FakeProvider { flow {
                if (header) emit(StreamFrame.ToolCallDelta("call-1", null, null, 0))
                emit(StreamFrame.ToolCallComplete("call-1", "echo", "{\"value\":1}", 0))
                emit(end("length"))
            } }
            assertEquals(listOf(
                ModelEvent.ToolCall("call-1", "echo", "{\"value\":1}"),
                ModelEvent.Finished(FinishReason.Length),
            ), client(provider).stream(request).toList())
        }
    }

    test("a completion without a stream end never publishes a call") {
        val events = client(FakeProvider { flowOf(StreamFrame.ToolCallComplete("call-1", "time", "{}", 0)) }).stream(request).toList()
        assertTrue((events.single() as ModelEvent.Failed).error is ModelError.Incomplete)
    }

    test("cancelling the collector cancels the provider's stream") {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Throwable>()
        val provider = FakeProvider { flow {
            emit(StreamFrame.TextDelta("partial"))
            started.complete(Unit)
            try { awaitCancellation() } catch (e: Throwable) { cancelled.complete(e); throw e }
        } }
        val seen = mutableListOf<ModelEvent>()
        with(testScope) {
            val job = launch { client(provider).stream(request).collect { seen += it } }
            started.await()
            job.cancelAndJoin()
        }
        assertTrue(cancelled.isCompleted)
        assertEquals(listOf<ModelEvent>(ModelEvent.TextDelta("partial")), seen)
    }

    test("maps provider failures to typed errors after the provider's own mapping") {
        fun failing(message: String) = client(FakeProvider { flow { throw IllegalStateException(message) } }) { IllegalStateException("mapped: ${it.message}") }
        suspend fun error(message: String) = (failing(message).stream(request).toList().single() as ModelEvent.Failed).error
        assertEquals(ModelError.Auth("mapped: 401 Unauthorized"), error("401 Unauthorized"))
        assertEquals(ModelError.Quota("mapped: 429 insufficient_quota"), error("429 insufficient_quota"))
        assertEquals(ModelError.Failed("mapped: bad request"), error("bad request"))
    }

    test("classifies the original failure, not the provider's friendlier message, as the executor's retries do") {
        fun failing(message: String) = client(FakeProvider { flow { throw IllegalStateException(message) } }) { IllegalStateException("You've hit your usage limit") }
        suspend fun error(message: String) = (failing(message).stream(request).toList().single() as ModelEvent.Failed).error
        assertEquals(ModelError.RateLimited("You've hit your usage limit"), error("429 Too Many Requests"))
        assertTrue(error("Connection refused") is ModelError.Unavailable)
        assertTrue(error("Connection reset by peer") is ModelError.Unavailable)
        assertTrue(error("Request timeout has expired") is ModelError.Unavailable)
        assertTrue(error("503 service unavailable").retryable)
        assertTrue(error("429 insufficient_quota") is ModelError.Quota)
        for (message in listOf("429 Too Many Requests", "Connection refused", "Connection reset by peer", "Request timeout has expired"))
            assertTrue(retryable(message), message)
    }

    test("nothing follows the finish, not even a later failure") {
        val provider = FakeProvider { flow { emit(StreamFrame.TextDelta("done")); emit(end("stop")); throw IllegalStateException("socket closed") } }
        assertEquals(listOf(ModelEvent.TextDelta("done"), ModelEvent.Finished(FinishReason.Stop)), client(provider).stream(request).toList())
    }

    test("a tool call known by index in one frame and by ID in the next stays one call") {
        val provider = FakeProvider { flowOf(
            StreamFrame.ToolCallDelta("c1", "echo", "{\"value\":", 0),
            StreamFrame.ToolCallDelta("c1", null, "1}", null),
            StreamFrame.ToolCallDelta(null, "time", "{", 1),
            StreamFrame.ToolCallDelta("c2", null, "}", 1),
            StreamFrame.ToolCallComplete("c2", "time", "{}", null),
            end(null),
        ) }
        assertEquals(listOf(
            ModelEvent.ToolCall("c1", "echo", "{\"value\":1}"),
            ModelEvent.ToolCall("c2", "time", "{}"),
            ModelEvent.Finished(FinishReason.ToolCalls),
        ), client(provider).stream(request).toList())
    }

    test("a stream that ends without a finish fails as incomplete, keeping its output") {
        val events = client(FakeProvider { flowOf(StreamFrame.TextDelta("cut")) }).stream(request).toList()
        assertEquals(ModelEvent.TextDelta("cut"), events.first())
        assertTrue((events.last() as ModelEvent.Failed).error is ModelError.Incomplete)
    }

    test("sends the request's model, instructions, history, tools and parameter overrides") {
        val provider = FakeProvider { flowOf(end("stop")) }
        val schema = Json.parseToJsonElement("""{"type":"object","properties":{"value":{"type":"string","description":"v"}},"required":["value"]}""").jsonObject
        client(provider).stream(request.copy(model = "other", tools = listOf(ToolSpec("echo", "Echo", schema)),
            parameters = ModelParameters(temperature = 0.2, maxOutputTokens = 64))).toList()
        val (prompt, model, tools) = provider.requests.single()
        assertEquals("other", model.id)
        assertEquals(listOf("Be brief.", "hi"), prompt.messages.map { it.textContent() })
        assertTrue(prompt.messages.first() is Message.System)
        assertEquals(listOf("echo"), tools.map { it.name })
        assertEquals(0.2, prompt.params.temperature)
        assertEquals(64, prompt.params.maxTokens)
    }

    test("every model source exposes its model as a ModelClient") {
        val provider = FakeProvider { flowOf(StreamFrame.TextDelta("ok"), end("stop")) }
        val source = object : ModelSource {
            override val id = "fake"
            override fun model(config: AgentConfig) = scriptedModel { _, _ -> error("Unused") }.copy(executor = koogExecutor(provider))
            override suspend fun models() = listOf(ModelInfo("scripted", tools = true, context = 8_000))
        }
        val client = source.client(AgentConfig(provider = "fake", model = "scripted"), null)
        assertEquals(listOf(ModelEvent.TextDelta("ok"), ModelEvent.Finished(FinishReason.Stop)), client.stream(request).toList())
        assertEquals(listOf(ModelInfo("scripted", tools = true, context = 8_000)), client.models())
    }
}
