package kinuvo.providers.koog

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.ModelProviderConfig
import kinuvo.server.plugin.PrivateFile
import kinuvo.server.plugin.ProviderKeys
import kinuvo.server.plugin.StoredProviderKey
import kinuvo.server.plugin.readText
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.message.MessagePart
import kotlinx.coroutines.flow.toList
import ai.koog.prompt.streaming.StreamFrame
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.http.content.OutgoingContent
import kinuvo.harness.builtin.*
import kinuvo.server.*
import kinuvo.server.store.*
import kinuvo.harness.builtin.tools.RawSchemaToolDescriptor
import kinuvo.protocol.model.CustomEndpointParams
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.io.files.Path
import kotlinx.serialization.json.*
import kotlin.test.*

private class CompatibleProviderTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    fun keys(files: AgentFiles) = ProviderKeys(files, Secrets())
}

val CompatibleProviderTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CompatibleProviderTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("compatible endpoint retains path and model ids and uses chat completions", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-provider").toFile()
                    val files = AgentFiles(Path(home.path))
                    var token = "first-key"
                    var sent: JsonObject? = null
                    val engine = MockEngine { request ->
                        assertEquals("localhost", request.url.host)
                        assertEquals(1234, request.url.port)
                        assertEquals("Bearer $token", request.headers[HttpHeaders.Authorization])
                        when (request.url.encodedPath) {
                            "/custom/v1/models" -> respond("""{"data":[{"id":"vendor/local-model","architecture":{"output_modalities":["image","text"]}},{"id":"another-model"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                            "/custom/v1/chat/completions" -> {
                                sent = Json.parseToJsonElement(request.body.text()).jsonObject
                                respond("""{"id":"test","object":"chat.completion","created":0,"model":"vendor/local-model","choices":[{"index":0,"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}],"usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                            }
                            else -> error("Unexpected path: ${request.url}")
                        }
                    }
                    val key = StoredProviderKey("test", "Test", "TEST_KEY", Secrets(), PrivateFile(Path(home.path, "key")), PrivateFile(Path(home.path, "ref")), { mapOf("TEST_KEY" to token) })
                    val provider = CompatibleProvider("local", ModelProviderConfig(baseUrl = "http://localhost:1234/custom/v1"), keys(files), null, engine, key = key)
                    try {
                        assertEquals(listOf("another-model", "vendor/local-model"), provider.models().map { it.id })
                        assertEquals(listOf("image", "text"), provider.models().first { it.id == "vendor/local-model" }.output)
                        token = "rotated-key"
                        assertTrue(provider.availability("vendor/local-model").actionable)
                        val model = provider.model(AgentConfig(provider = "local", model = "vendor/local-model"), ModelInfo("vendor/local-model", tools = true, reasoning = emptyList()))
                        assertTrue(model.model.supports(LLMCapability.OpenAIEndpoint.Completions))
                        val schema = Json.parseToJsonElement("""{"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}""").jsonObject
                        val history = listOf(SessionEntry.Reasoning("old summary", encrypted = "old-openai-state"), SessionEntry.UserMessage("hello"))
                        val response = model.executor.execute(SessionMessages(model).prompt("instructions", history), model.model, listOf(RawSchemaToolDescriptor("echo", "Echo", schema)))
                        assertEquals("hello", response.parts.filterIsInstance<MessagePart.Text>().single().text)
                        val request = assertNotNull(sent)
                        assertEquals("vendor/local-model", request.getValue("model").jsonPrimitive.content)
                        assertEquals(schema, request.getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject.getValue("parameters"))
                        assertNull(request["reasoning"])
                        assertNull(request["store"])
                        assertEquals(listOf("system", "user"), request.getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content })
                        assertFalse(request.toString().contains("old-openai-state"))
                        val continuation = SessionMessages(model).prompt("", parallelToolHistory())
                        model.executor.execute(continuation, model.model)
                        assertParallelToolMessages(assertNotNull(sent))
                        assertTrue(sent?.get("tools")?.jsonArray.orEmpty().isEmpty())
                    } finally { provider.close(); home.deleteRecursively() }
                }
            }
        }

        test("model keys live in their own accounts and only move from an account with one possible owner", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-token").toFile()
                    val files = AgentFiles(Path(home.path))
                    class Memory(override val name: String, var value: String? = null) : kinuvo.server.plugin.Keychain {
                        override suspend fun read() = value
                        override suspend fun write(token: String) { value = token }
                        override suspend fun delete() { value = null }
                    }
                    val accounts = mutableMapOf<String, Memory>()
                    fun account(name: String) = accounts.getOrPut(name) { Memory(name) }
                    val keys = ProviderKeys(files, Secrets()) { name -> account(name) }
                    val bearers = mutableListOf<String?>()
                    val engine = MockEngine { request ->
                        bearers += request.headers[HttpHeaders.Authorization]
                        respond("""{"data":[{"id":"m"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                    fun provider(id: String, configured: Set<String> = setOf(id), required: Boolean = false) =
                        CompatibleProvider(id, ModelProviderConfig(baseUrl = "http://localhost:1/v1", apiKeyRequired = required), keys, null, engine, configured = configured)
                    suspend fun models(id: String, configured: Set<String> = setOf(id)) = provider(id, configured).also { it.models(); it.close() }
                    try {
                        account("bitwarden").value = "0.bitwarden-token"
                        account("custom-bitwarden").value = "0.moved-earlier"
                        models("bitwarden"); models("custom-bitwarden", setOf("bitwarden", "custom-bitwarden"))
                        assertEquals(listOf<String?>(null, null), bearers, "a password manager's token is never a bearer")
                        assertEquals("0.bitwarden-token", account("bitwarden").value)
                        assertEquals("0.moved-earlier", account("custom-bitwarden").value)
                        account("bitwarden").value = null
                        models("bitwarden")
                        assertNull(account("bitwarden").value, "reading a model key never restores a disconnected token")
                        val own = provider("bitwarden", required = true)
                        own.apiKey!!.save("0.valid-model-key")
                        own.models(); own.close()
                        assertEquals("Bearer 0.valid-model-key", bearers.last())
                        assertEquals("0.valid-model-key", account("model-key_bitwarden").value)
                        assertNull(account("bitwarden").value)

                        bearers.clear()
                        account("custom-foo").value = "sk-either"
                        val both = setOf("foo", "custom-foo")
                        models("foo", both); models("custom-foo", both)
                        assertEquals(listOf<String?>(null, null), bearers, "an account two providers could own needs the key entered again")
                        assertEquals("sk-either", account("custom-foo").value)

                        bearers.clear()
                        models("foo")
                        assertEquals(listOf<String?>("Bearer sk-either"), bearers)
                        assertEquals("sk-either", account("model-key_foo").value)
                        assertNull(account("custom-foo").value)
                        account("bar").value = "sk-bare"
                        models("bar")
                        assertEquals("Bearer sk-bare", bearers.last())
                        assertNull(account("bar").value)
                        assertEquals("sk-bare", account("model-key_bar").value)
                    } finally { home.deleteRecursively() }
                }
            }
        }

        test("providers are built from the config that was validated", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-snapshot").toFile()
                    val files = AgentFiles(Path(home.path))
                    val options = ModelProviderConfig(baseUrl = "http://localhost:1/v1", apiKeyRequired = false)
                    var reads = 0
                    val store = object : kinuvo.server.plugin.CustomProviderStore {
                        override fun customProviders() = if (reads++ == 0) mapOf("ok" to options) else mapOf("Bad ID" to options)
                        override fun saveCustomProvider(id: String, options: ModelProviderConfig) {}
                    }
                    val providers = compatibleProviders(keys(files), store)
                    try {
                        assertEquals(listOf("custom/ok"), providers.modelSources.map { it.id })
                    } finally { providers.close(); home.deleteRecursively() }
                }
            }
        }

        test("compatible endpoint streams without authentication", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                            val home = temporaryDirectories.create("koog-stream").toFile()
                            val files = AgentFiles(Path(home.path))
                            var sent: JsonObject? = null
                            var authorization: String? = null
                            val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
                            server.createContext("/v1/chat/completions") { exchange ->
                                authorization = exchange.requestHeaders.getFirst(HttpHeaders.Authorization)
                                sent = Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject
                                val response = """data: {"id":"test","object":"chat.completion.chunk","created":0,"model":"local","choices":[{"index":0,"delta":{"role":"assistant","content":"hello"},"finish_reason":null}]}

                     data: {"id":"test","object":"chat.completion.chunk","created":0,"model":"local","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}

                     data: [DONE]

                    """.replace("\n data:", "\ndata:").toByteArray()
                                exchange.responseHeaders.set(HttpHeaders.ContentType, "text/event-stream")
                                exchange.sendResponseHeaders(200, response.size.toLong())
                                exchange.responseBody.use { it.write(response) }
                            }
                            server.start()
                            val key = StoredProviderKey("test", "Test", "TEST_KEY", Secrets(), PrivateFile(Path(home.path, "key")), PrivateFile(Path(home.path, "ref")), { emptyMap() })
                            val provider = CompatibleProvider("local", ModelProviderConfig(baseUrl = "http://127.0.0.1:${server.address.port}/v1/", apiKeyRequired = false), keys(files), null, key = key)
                            try {
                                assertTrue(provider.availability("local").actionable)
                                val model = provider.model(AgentConfig(provider = "local", model = "local"), ModelInfo("local", tools = true, reasoning = emptyList()))
                                val frames = model.executor.executeStreaming(prompt("test") { user("hello") }, model.model).toList()
                                assertEquals("hello", frames.filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text })
                                assertTrue(frames.any { it is StreamFrame.End })
                                assertNull(authorization)
                                assertTrue(assertNotNull(sent).getValue("stream").jsonPrimitive.boolean)
                                val continuation = SessionMessages(model).prompt("", parallelToolHistory())
                                model.executor.executeStreaming(continuation, model.model).toList()
                                assertParallelToolMessages(assertNotNull(sent))
                            } finally { provider.close(); server.stop(0); home.deleteRecursively() }
                }
            }
        }

        test("endpoint configuration round trips and separates custom providers", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-config").toFile()
                    val files = AgentFiles(Path(home.path))
                    val options = ModelProviderConfig(baseUrl = "http://localhost:1234/v1/", models = listOf(ModelInfo("local", tools = true, reasoning = emptyList())), apiKeyRequired = false)
                    try {
                        files.updateConfig { it.copy(providers = mapOf("local" to options)) }
                        assertEquals(options, files.config().providers["local"])
                        val providers = compatibleProviders(keys(files), files)
                        try {
                            assertEquals(listOf("custom/local"), providers.modelSources.map { it.id })
                            val local = providers.providerAdmins.single()
                            assertEquals(options.models, local.models())
                            assertTrue(local.availability("local").actionable)
                        } finally { providers.close() }
                    } finally { home.deleteRecursively() }
                }
            }
        }

        test("new endpoints are saved and available without restart", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-endpoint").toFile()
                    val files = AgentFiles(Path(home.path))
                    val plugins = compatibleProviders(keys(files), files)
                    try {
                        val endpoints = assertNotNull(plugins.customEndpoints)
                        val params = CustomEndpointParams(id = "studio", baseUrl = "http://localhost:1234/v1", model = "my-model")
                        val ref = endpoints.save(params)
                        assertEquals("custom/studio", ref.provider)
                        assertEquals(listOf("my-model"), plugins.providerAdmins.single().models().map { it.id })
                        assertEquals("http://localhost:1234/v1/", files.config().providers["studio"]?.baseUrl)
                        assertFailsWith<IllegalArgumentException> { endpoints.save(params) }
                    } finally { plugins.close(); home.deleteRecursively() }
                }
            }
        }

        test("validates endpoint") {
            with(it) {
                assertEquals("http://localhost:1234/v1/", endpoint("http://localhost:1234/v1"))
                for (url in listOf("", "file:///tmp/model", "https://key@example.com", "https://example.com?key=secret")) assertFailsWith<IllegalArgumentException> { endpoint(url) }
            }
        }
    }
}

private fun OutgoingContent.text(): String = when (this) {
    is TextContent -> text
    is OutgoingContent.ContentWrapper -> delegate().text()
    else -> error("Unexpected request content")
}

private fun parallelToolHistory() = listOf(
    SessionEntry.UserMessage("Read both files"),
    SessionEntry.ToolCall(ToolCallId("first"), "read", "{}"),
    SessionEntry.ToolCall(ToolCallId("second"), "read", "{}"),
    SessionEntry.ToolResult(ToolCallId("first"), "read", "one"),
    SessionEntry.ToolResult(ToolCallId("second"), "read", "two"),
)

private fun assertParallelToolMessages(request: JsonObject) {
    val messages = request.getValue("messages").jsonArray.map { it.jsonObject }
    assertEquals(listOf("user", "assistant", "tool", "tool"), messages.map { it.getValue("role").jsonPrimitive.content })
    assertEquals(listOf("first", "second"), messages[1].getValue("tool_calls").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content })
    assertEquals(listOf("first", "second"), messages.drop(2).map { it.getValue("tool_call_id").jsonPrimitive.content })
}
