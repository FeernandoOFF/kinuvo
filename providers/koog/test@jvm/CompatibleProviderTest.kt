package kinuvo.providers.koog

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.harness.AgentConfig
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelRequest
import kinuvo.harness.ModelUsage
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
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.DefaultClientSSESession
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.sse.SSEClientContent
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
import java.io.File
import kotlinx.io.files.Path
import kotlinx.serialization.json.*
import kotlin.test.*

/** Answers every request with [body] as a server-sent event stream, which MockEngine can't. */
private class SseEngine(private val body: String) : HttpClientEngineBase("sse-test") {
    override val config = HttpClientEngineConfig()
    override val supportedCapabilities = setOf(SSECapability, HttpTimeoutCapability)

    @OptIn(InternalAPI::class)
    override suspend fun execute(data: HttpRequestData) = HttpResponseData(HttpStatusCode.OK, GMTDate(),
        headersOf(HttpHeaders.ContentType, "text/event-stream"), HttpProtocolVersion.HTTP_1_1,
        DefaultClientSSESession(data.body as SSEClientContent, ByteReadChannel(body)), callContext())
}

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

        test("a compatible provider streams through its ModelClient, assembling partial tool calls", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-client").toFile()
                    val files = AgentFiles(Path(home.path))
                    fun chunk(delta: String, finish: String = "null", usage: String = "") =
                        "data: {\"id\":\"t\",\"object\":\"chat.completion.chunk\",\"created\":0,\"model\":\"local\",\"choices\":[{\"index\":0,\"delta\":$delta,\"finish_reason\":$finish}]$usage}\n\n"
                    val stream = chunk("""{"role":"assistant","content":"Checking"}""") +
                        chunk("""{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"echo","arguments":""}}]}""") +
                        chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"{\"value\":"}}]}""") +
                        chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"\"hi\"}"}}]}""") +
                        chunk("{}", "\"tool_calls\"", ""","usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}""") + "data: [DONE]\n\n"
                    val provider = CompatibleProvider("local", ModelProviderConfig(baseUrl = "http://localhost:1234/v1", apiKeyRequired = false), keys(files), null, SseEngine(stream))
                    try {
                        val client = provider.client(AgentConfig(provider = "local", model = "local"), ModelInfo("local", tools = true, reasoning = emptyList()))
                        val events = client.stream(ModelRequest("local", "", listOf(SessionEntry.UserMessage("hi")))).toList()
                        assertEquals(listOf(
                            ModelEvent.TextDelta("Checking"),
                            ModelEvent.ToolCall("call_1", "echo", """{"value":"hi"}"""),
                            ModelEvent.Finished(FinishReason.ToolCalls, ModelUsage(4, 2, 6)),
                        ), events)
                    } finally { provider.close(); home.deleteRecursively() }
                }
            }
        }

        test("a custom provider reads and sends only its own key, never an older account or a manager's token", testConfig = TestConfig.testScope(true)) {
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
                    fun provider(id: String) = CompatibleProvider(id, ModelProviderConfig(baseUrl = "http://localhost:1/v1", apiKeyRequired = true), keys, null, engine)
                    try {
                        val old = listOf("bitwarden", "1password", "custom-bitwarden", "custom-foo", "foo", "openai", "custom-openai", "bar", "custom-bar")
                        old.forEach { account(it).value = "old-$it" }
                        listOf("bitwarden", "1password", "foo", "openai", "bar").forEach { id ->
                            val p = provider(id)
                            assertEquals(false, p.apiKey!!.status().configured, id)
                            p.close()
                        }
                        assertTrue(bearers.isEmpty())
                        old.forEach { assertEquals("old-$it", account(it).value, "left untouched") }

                        val foo = provider("foo")
                        foo.apiKey!!.save("sk-foo")
                        foo.models(); foo.close()
                        assertEquals(listOf<String?>("Bearer sk-foo"), bearers)
                        assertEquals("sk-foo", account("model-key_foo").value)
                        old.forEach { assertEquals("old-$it", account(it).value) }
                        val again = provider("foo")
                        again.models(); again.close()
                        assertEquals("Bearer sk-foo", bearers.last())
                        val bar = provider("bar")
                        assertFailsWith<IllegalStateException> { bar.models() }
                        bar.close()
                        assertEquals(2, bearers.size, "an unset key sends nothing, whatever sits in older accounts")
                    } finally { home.deleteRecursively() }
                }
            }
        }

        test("an upgraded provider needs its key entered again instead of falling back to the shared environment key", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-reentry").toFile()
                    File(home, ".env").writeText("OPENAI_COMPATIBLE_API_KEY=shared-env\nOWN_KEY=own-env\n")
                    val files = AgentFiles(Path(home.path))
                    class Memory(override val name: String, var value: String? = null) : kinuvo.server.plugin.Keychain {
                        override suspend fun read() = value
                        override suspend fun write(token: String) { value = token }
                        override suspend fun delete() { value = null }
                    }
                    val accounts = mutableMapOf<String, Memory>()
                    val keys = ProviderKeys(files, Secrets()) { name -> accounts.getOrPut(name) { Memory(name) } }
                    val bearers = mutableListOf<String?>()
                    val engine = MockEngine { request ->
                        bearers += request.headers[HttpHeaders.Authorization]
                        respond("""{"data":[{"id":"m"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                    fun provider(id: String, env: String? = null) = CompatibleProvider(id, ModelProviderConfig(baseUrl = "http://localhost:1/v1", apiKeyRequired = true, apiKeyEnv = env), keys, null, engine)
                    try {
                        accounts.getOrPut("custom-foo") { Memory("custom-foo") }.value = "old-key"
                        val foo = provider("foo")
                        assertFailsWith<IllegalStateException> { foo.models() }
                        assertTrue(bearers.isEmpty(), "the shared environment key isn't sent")
                        val availability = foo.availability("m")
                        assertTrue("again in Settings → Model providers" in availability.toString())
                        assertEquals(false, foo.apiKey!!.status().configured)
                        assertEquals("old-key", accounts.getValue("custom-foo").value, "the old key is left alone")

                        foo.apiKey!!.save("sk-new")
                        foo.models()
                        assertEquals(listOf<String?>("Bearer sk-new"), bearers)
                        assertEquals(true, foo.apiKey!!.status().configured)
                        foo.close()

                        bearers.clear()
                        accounts.getOrPut("bar") { Memory("bar") }.value = "old-bar"
                        val bar = provider("bar", env = "OWN_KEY")
                        bar.models(); bar.close()
                        assertEquals(listOf<String?>("Bearer own-env"), bearers, "a variable the owner chose for this provider still applies")
                    } finally { home.deleteRecursively() }
                }
            }
        }

        test("removing the saved key mid-request never falls back to the shared key, and another part's bare account isn't an old key", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("koog-race").toFile()
                    File(home, ".env").writeText("OPENAI_COMPATIBLE_API_KEY=shared-env\n")
                    val files = AgentFiles(Path(home.path))
                    class Memory(override val name: String, var value: String? = null, var vanishesAfterFirstRead: Boolean = false) : kinuvo.server.plugin.Keychain {
                        override suspend fun read() = value.also { if (vanishesAfterFirstRead) value = null }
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
                    fun provider(id: String) = CompatibleProvider(id, ModelProviderConfig(baseUrl = "http://localhost:1/v1", apiKeyRequired = true), keys, null, engine)
                    try {
                        account("custom-foo").value = "old-key"
                        account("model-key_foo").apply { value = "sk-own"; vanishesAfterFirstRead = true }
                        val foo = provider("foo")
                        runCatching { foo.models() }
                        assertTrue(bearers.none { it == "Bearer shared-env" }, "a key removed between reads never lets the shared key in: $bearers")
                        foo.close()

                        bearers.clear()
                        account("protonpass").value = "pat-token"
                        val proton = provider("protonpass")
                        assertFalse(proton.availability("m").actionable, "a bare account may hold an earlier version's key")
                        runCatching { proton.models() }
                        assertTrue(bearers.none { it == "Bearer shared-env" }, "$bearers")
                        proton.apiKey!!.save("sk-proton"); proton.models(); proton.close()
                        assertEquals("Bearer sk-proton", bearers.last())

                        bearers.clear()
                        File(home, "credentials").apply { mkdirs() }.resolve("custom-bar-key").writeText("sk-old")
                        val bar = provider("bar")
                        runCatching { bar.models() }; bar.close()
                        assertTrue(bearers.none { it == "Bearer shared-env" }, "a prefixed key file counts even with a keychain: $bearers")

                        bearers.clear()
                        account("baz").value = "sk-old"
                        val named = CompatibleProvider("baz", ModelProviderConfig(baseUrl = "http://localhost:1/v1", apiKeyRequired = true, apiKeyEnv = "OPENAI_COMPATIBLE_API_KEY"), keys, null, engine)
                        runCatching { named.models() }; named.close()
                        assertTrue(bearers.none { it == "Bearer shared-env" }, "naming the shared variable doesn't skip the guard: $bearers")

                        bearers.clear()
                        account("bitwarden").value = "0.token"
                        File(home, "credentials").apply { mkdirs() }.resolve("bitwarden-reference").writeText("\${OLD_BITWARDEN_ENDPOINT_KEY}")
                        val bitwarden = provider("bitwarden")
                        assertFalse(bitwarden.availability("m").actionable)
                        runCatching { bitwarden.models() }; bitwarden.close()
                        assertTrue(bearers.none { it == "Bearer shared-env" }, "an earlier version's bare reference still counts: $bearers")

                        bearers.clear()
                        File(home, "credentials").resolve("bitwarden-reference").delete()
                        File(home, "credentials").resolve("bitwarden-key").writeText("sk-old")
                        val noKeychain = CompatibleProvider("bitwarden", ModelProviderConfig(baseUrl = "http://localhost:1/v1", apiKeyRequired = true), ProviderKeys(files, Secrets()), null, engine)
                        runCatching { noKeychain.models() }; noKeychain.close()
                        assertTrue(bearers.none { it == "Bearer shared-env" }, "an earlier version's key file on a host without a keychain still counts: $bearers")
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
