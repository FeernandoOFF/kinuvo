package kinuvo.providers.codex

import kinuvo.testing.fixedSources
import kinuvo.testing.testClock

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.server.AgentRun
import kinuvo.testing.harness.*

import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.ktor.fromKtorClient
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.streaming.StreamFrame
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kinuvo.harness.AgentConfig
import kinuvo.harness.builtin.TokenUsageCapture
import kinuvo.harness.Agent
import kinuvo.harness.builtin.AgentModel
import kinuvo.harness.builtin.AgentRun
import kinuvo.server.store.RoomSessions
import kinuvo.testing.server.inMemoryDatabase
import kotlinx.io.files.Path
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.usage.RequestMetrics
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.yield
import kotlin.reflect.KClass
import kotlin.test.*

private class CodexMeasurementsTestFixture {
    suspend fun AgentModel.measure(): Pair<List<AgentEvent>, RequestMetrics> {
        val store = RoomSessions(inMemoryDatabase(Path(".")), fixedSources())
        val agent = Agent(AgentId("test"), "Test", AgentConfig())
        val session = store.createSession(agent.id, "Help the user")
        val events = AgentRun(agent, store, this, emptyList()).run(session.id, "Hi").toList()
        return events to store.entries(agent.id, session.id).filterIsInstance<SessionEntry.Measurement>().single().metrics
    }
}

val CodexMeasurementsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CodexMeasurementsTestFixture() } asContextForEach {
        test("plan usage failure surfaces before streaming decoder", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val http = HttpClient(MockEngine { error("No network expected") })
                    val base = KoogHttpClient.fromKtorClient("test", KotlinLogging.logger("test"), http)
                    val transport = CodexMeasurements(object : KoogHttpClient by base {
                        override fun <T : Any, R : Any, O : Any> sse(path: String, requestBody: T, requestBodyType: KClass<T>,
                            dataFilter: (String?) -> Boolean, decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?,
                            parameters: Map<String, String>, headers: Map<String, String>): Flow<O> = flow {
                            val event = """{"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}}"""
                            if (dataFilter(event)) processStreamingChunk(decodeStreamingResponse(event))?.let { emit(it) }
                        }
                    })
                    try {
                        val error = assertFailsWith<IllegalStateException> {
                            transport.sse("responses", "{}", String::class, { true }, { error("Must surface plan failure before decoding") }, { it }, emptyMap(), emptyMap()).toList()
                        }
                        assertTrue(error.message.orEmpty().contains("usage limit reached"))
                        assertTrue(error.message.orEmpty().contains("https://chatgpt.com/settings/usage"))
                    } finally { http.close() }
                }
            }
        }

        test("metadata does not interrupt response streaming", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val events = listOf(
                        """{"type":"response.metadata","metadata":{"request_id":"test"}}""",
                        """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"Hello","sequence_number":1}""",
                        """{"type":"response.metadata","metadata":{}}""",
                        """{"type":"response.completed","sequence_number":2,"response":{"id":"resp_1","created_at":0,"model":"test","status":"completed","output":[],"parallel_tool_calls":true,"text":{},"usage":{"input_tokens":10,"output_tokens":1,"total_tokens":11,"input_tokens_details":{"cached_tokens":4},"output_tokens_details":{"reasoning_tokens":0}}}}""",
                    )
                    val http = HttpClient(MockEngine { error("No network expected") })
                    val transport = object : KoogHttpClient by KoogHttpClient.fromKtorClient("test", KotlinLogging.logger("test"), http) {
                        override fun <T : Any, R : Any, O : Any> sse(path: String, requestBody: T, requestBodyType: KClass<T>,
                            dataFilter: (String?) -> Boolean, decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?,
                            parameters: Map<String, String>, headers: Map<String, String>): Flow<O> = flow {
                            events.filter(dataFilter).forEach { data ->
                                processStreamingChunk(decodeStreamingResponse(data))?.let { emit(it) }
                            }
                        }
                    }
                    val client = OpenAILLMClient(
                        OpenAIClientSettings(baseUrl = CODEX_BASE_URL, responsesAPIPath = "responses"),
                        httpClient = CodexMeasurements(transport),
                    )
                    try {
                        val (events, metrics) = openAIModel(AgentConfig(), client).measure()
                        assertEquals("Hello", events.filterIsInstance<AgentEvent.TextMessageEnd>().single().text)
                        assertTrue(metrics.success)
                        assertEquals(4, metrics.cachedTokens)
                        assertEquals(0, metrics.reasoningTokens)
                    } finally { client.close(); http.close() }
                }
            }
        }

        test("stream errors surface their message in any shape") {
            with(it) {
                assertEquals("Stream reset (server_error)", streamError("""{"type":"error","error":{"type":"server_error","message":"Stream reset"}}"""))
                assertEquals("Rate limited (rate_limit_exceeded)", streamError("""{"type":"error","code":"rate_limit_exceeded","message":"Rate limited","sequence_number":3}"""))
                assertEquals("The model stream failed without details. Try again.", streamError("""{"type":"error"}"""))
                assertNull(streamError("""{"type":"response.output_text.delta","delta":"hi"}"""))
            }
        }

        test("chat gpt plan namespace tools decode with koog", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tools = """"tools":[{"type":"namespace","name":"kinuvo","description":"Kinuvo tools","tools":[{"type":"function","name":"echo","parameters":{"type":"object","properties":{}},"strict":false}]}]"""
                    val response = """"id":"resp_1","created_at":0,"model":"test","parallel_tool_calls":true,"text":{},$tools"""
                    val events = listOf(
                        """{"type":"response.created","sequence_number":0,"response":{$response,"status":"in_progress","output":[]}}""",
                        """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"Hello","sequence_number":1}""",
                        """{"type":"response.completed","sequence_number":2,"response":{$response,"status":"completed","output":[],"usage":{"input_tokens":10,"output_tokens":1,"total_tokens":11,"input_tokens_details":{"cached_tokens":0},"output_tokens_details":{"reasoning_tokens":0}}}}""",
                    )
                    val http = HttpClient(MockEngine { error("No network expected") })
                    val transport = object : KoogHttpClient by KoogHttpClient.fromKtorClient("test", KotlinLogging.logger("test"), http) {
                        override fun <T : Any, R : Any, O : Any> sse(path: String, requestBody: T, requestBodyType: KClass<T>,
                            dataFilter: (String?) -> Boolean, decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?,
                            parameters: Map<String, String>, headers: Map<String, String>): Flow<O> = flow {
                            events.filter(dataFilter).forEach { data -> processStreamingChunk(decodeStreamingResponse(data))?.let { emit(it) } }
                        }
                    }
                    val client = OpenAILLMClient(OpenAIClientSettings(baseUrl = CODEX_BASE_URL, responsesAPIPath = "responses"), httpClient = CodexMeasurements(transport))
                    try {
                        val (events, metrics) = openAIModel(AgentConfig(), client).measure()
                        assertEquals("Hello", events.filterIsInstance<AgentEvent.TextMessageEnd>().singleOrNull()?.text, events.toString())
                        assertTrue(metrics.success)
                    } finally { client.close(); http.close() }
                }
            }
        }

        test("complete codex requests use sse for compression nodes", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val http = HttpClient(MockEngine { error("Codex must use SSE") })
                    var streamed = false
                    val transport = object : KoogHttpClient by KoogHttpClient.fromKtorClient("test", KotlinLogging.logger("test"), http) {
                        override fun <T : Any, R : Any, O : Any> sse(path: String, requestBody: T, requestBodyType: KClass<T>,
                            dataFilter: (String?) -> Boolean, decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?,
                            parameters: Map<String, String>, headers: Map<String, String>): Flow<O> = flow {
                            streamed = true
                            val events = listOf(
                                """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"Summary","sequence_number":1}""",
                                """{"type":"response.output_text.done","item_id":"msg_1","output_index":0,"content_index":0,"text":"Summary","sequence_number":2}""",
                                """{"type":"response.completed","sequence_number":3,"response":{"id":"resp_1","created_at":0,"model":"test","status":"completed","output":[],"parallel_tool_calls":true,"text":{},"usage":{"input_tokens":10,"output_tokens":1,"total_tokens":11,"input_tokens_details":{"cached_tokens":0},"output_tokens_details":{"reasoning_tokens":0}}}}""",
                            )
                            events.filter(dataFilter).forEach { data -> processStreamingChunk(decodeStreamingResponse(data))?.let { emit(it) } }
                        }
                    }
                    val configured = openAIModel(AgentConfig(), ResponsesLLMClient(OpenAIClientSettings(baseUrl = CODEX_BASE_URL, responsesAPIPath = "responses"), transport))
                    try {
                        val response = configured.executor.execute(kinuvo.harness.builtin.SessionMessages(configured).prompt("Summarize", listOf(SessionEntry.UserMessage("history"))), configured.model)
                        assertTrue(streamed)
                        assertEquals("Summary", response.textContent())
                        assertEquals(10, response.metaInfo.inputTokensCount)
                    } finally { configured.executor.close(); http.close() }
                }
            }
        }

        test("usage distinguishes unknown from zero and handles malformed events") {
            with(it) {
                val capture = TokenUsageCapture()
                capture.read("not json")
                capture.read("""{"type":{}}""")
                assertNull(capture.cached)
                capture.read("""{"type":"response.completed","response":{"usage":{"input_tokens":2000,"output_tokens":150,"input_tokens_details":{"cached_tokens":0},"output_tokens_details":{"reasoning_tokens":42}}}}""")
                assertEquals(2000, capture.input)
                assertEquals(150, capture.output)
                assertEquals(0, capture.cached)
                assertEquals(42, capture.reasoning)
                assertNull(capture.cacheWrite)
                assertEquals(true, capture.completed)
                capture.read("""{"type":"response.incomplete","response":{"usage":{"input_tokens":3000,"output_tokens":200}}}""")
                assertEquals(false, capture.completed)
                assertNull(capture.cached)
                assertNull(capture.reasoning)
            }
        }

        test("streaming usage is request local even when requests overlap", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val http = HttpClient(MockEngine { error("No network expected") })
                    val base = KoogHttpClient.fromKtorClient("test", KotlinLogging.logger("test"), http)
                    val transport = CodexMeasurements(object : KoogHttpClient by base {
                        override fun <T : Any, R : Any, O : Any> sse(path: String, requestBody: T, requestBodyType: KClass<T>,
                            dataFilter: (String?) -> Boolean, decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?,
                            parameters: Map<String, String>, headers: Map<String, String>): Flow<O> = flow {
                            yield()
                            val event = """{"type":"response.completed","response":{"usage":{"input_tokens":2000,"output_tokens":100,"input_tokens_details":{"cached_tokens":$requestBody}}}}"""
                            processStreamingChunk(decodeStreamingResponse(event))?.let { emit(it) }
                        }
                    })
                    suspend fun measure(cached: Int): RequestMetrics {
                        val model = scriptedModel { _, _ -> flow {
                            transport.sse("responses", "$cached", String::class, { true }, { it }, { it }, emptyMap(), emptyMap()).collect {
                                emit(StreamFrame.TextDelta("done"))
                            }
                            emit(StreamFrame.End())
                        } }
                        return model.measure().second
                    }
                    try {
                        val zero = async { measure(0) }
                        val hit = async { measure(1024) }
                        assertEquals(0, zero.await().cachedTokens)
                        val result = hit.await()
                        assertEquals(1024, result.cachedTokens)
                        assertEquals(2000, result.inputTokens)
                        assertEquals(100, result.outputTokens)
                        assertNotNull(result.firstTokenMs)
                        assertTrue(result.success)
                    } finally { http.close() }
                }
            }
        }
    }
}
