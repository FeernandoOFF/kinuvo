@file:OptIn(InternalAPI::class)

package kinuvo.providers.codex

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.*
import ai.koog.agents.core.tools.ToolDescriptor
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kinuvo.harness.AgentConfig
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import kotlin.test.*

val OpenAIProviderTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("discovers models and uses api authentication for responses", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val key: suspend () -> String? = { "test-key" }
            var sent: JsonObject? = null
            val engine = MockEngine { request ->
                assertEquals("api.openai.com", request.url.host)
                assertEquals("Bearer test-key", request.headers[HttpHeaders.Authorization])
                assertNull(request.headers["chatgpt-account-id"])
                if (request.url.encodedPath == "/v1/models") respond("""{"data":[{"id":"gpt-test"},{"id":"text-embedding-3-small"},{"id":"gpt-audio"}]}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                else {
                    assertEquals("/v1/responses", request.url.encodedPath)
                    fun body(content: io.ktor.http.content.OutgoingContent): String = when (content) {
                        is TextContent -> content.text
                        is io.ktor.http.content.OutgoingContent.ContentWrapper -> body(content.delegate())
                        else -> error("Unexpected request body")
                    }
                    sent = Json.parseToJsonElement(body(request.body)).jsonObject
                    respond("""{"error":{"message":"invalid test key"}}""", HttpStatusCode.Unauthorized,
                        headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
            val http = openAIHttpClient(key, object : HttpClientEngineBase("test") {
                override val config = engine.config
                override val supportedCapabilities = engine.supportedCapabilities + SSECapability
                override suspend fun execute(data: HttpRequestData): HttpResponseData = engine.execute(data)
                override fun close() { super.close(); engine.close() }
            })
            val provider = OpenAIProvider(key, http = http)
            try {
                assertTrue(provider.availability("gpt-test").actionable)
                assertEquals(listOf("gpt-test"), provider.models().map { it.id })
                val model = provider.model(AgentConfig(provider = "openai", model = "gpt-test"), ModelInfo("gpt-test", reasoning = emptyList(), tools = true))
                assertSame(provider.promptExecutor, model.executor)
                assertSame(provider.promptExecutor, provider.model(AgentConfig(provider = "openai", model = "gpt-test")).executor)
                val error = assertFailsWith<IllegalStateException> {
                    model.request("Stable instructions", listOf(SessionEntry.UserMessage("hello")), listOf(ToolDescriptor("z", "Z"), ToolDescriptor("a", "A"))).toList()
                }
                assertTrue(error.message.orEmpty().contains("API key"))
                val request = assertNotNull(sent)
                assertEquals("Stable instructions", request["instructions"]?.jsonPrimitive?.content)
                assertEquals(false, request["store"]?.jsonPrimitive?.boolean)
                assertNull(request["reasoning"])
                assertTrue(request.getValue("tools").jsonArray.all { it.jsonObject["strict"]?.jsonPrimitive?.boolean == false })
                assertEquals(listOf("a", "z"), request.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content })
                assertFailsWith<IllegalStateException> {
                    model.request("Answer now", listOf(SessionEntry.UserMessage("hello")), emptyList()).toList()
                }
                assertTrue(sent?.get("tools")?.jsonArray.orEmpty().isEmpty())
            } finally { provider.close() }
        }
    }

    test("missing key has an actionable setup reason", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val provider = OpenAIProvider({ null })
            try {
                val state = provider.availability("custom")
                assertFalse(state.actionable)
                assertEquals("needs_api_key", state.reasonCode)
            } finally { provider.close() }
        }
    }
}
