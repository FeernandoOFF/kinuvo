package kinuvo.providers.koog

import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.CUSTOM_PROVIDERS
import kinuvo.server.plugin.CustomEndpoints
import kinuvo.server.plugin.ImageGeneration
import kinuvo.server.plugin.CustomProviderStore
import kinuvo.server.plugin.Keychain
import kinuvo.server.plugin.ModelProviderConfig
import kinuvo.server.plugin.ProviderAdmin
import kinuvo.server.plugin.ProviderApiKey
import kinuvo.server.plugin.ProviderKeys
import kinuvo.server.plugin.ProviderPlugin
import kinuvo.server.plugin.StoredProviderKey
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.ktor.fromKtorClient
import ai.koog.prompt.Prompt
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.message.Message
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.http.contentType
import kinuvo.harness.builtin.*
import kinuvo.server.*
import kinuvo.protocol.session.Attachment
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.model.ModelInfo
import kotlinx.serialization.json.*
import kinuvo.protocol.plugin.PluginDefinition
import kinuvo.protocol.model.CustomEndpointParams
import kinuvo.protocol.model.ProviderRef
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun compatibleProviders(keys: ProviderKeys, configs: CustomProviderStore, attachments: ((Attachment) -> ByteArray)? = null): CompatibleEndpoints {
    val saved = configs.customProviders()
    saved.forEach { (id, options) ->
        require(id.matches(Regex("[a-z][a-z0-9-]{0,63}"))) { "Invalid model provider ID: $id" }
        endpoint(options.baseUrl.orEmpty())
    }
    return CompatibleEndpoints(keys, configs, attachments, saved)
}

private fun keyAccount(id: String) = "model-key_$id"

/** A custom provider's key, in `model-key_<id>` and nowhere else: no other account is ever read, so a password manager's token or another provider's key can't be sent to its endpoint. */
private fun customKey(id: String, options: ModelProviderConfig, keys: ProviderKeys): StoredProviderKey =
    StoredProviderKey(keyAccount(id), options.name ?: id, options.apiKeyEnv ?: "OPENAI_COMPATIBLE_API_KEY", keys.secrets,
        keys.store(keyAccount(id)), keys.reference(keyAccount(id)), { keys.storage.loadEnv() })

internal class CompatibleProvider(
    private val configId: String,
    private val options: ModelProviderConfig,
    keys: ProviderKeys,
    private val attachments: ((Attachment) -> ByteArray)?,
    engine: HttpClientEngine = providerEngine(),
    private val key: StoredProviderKey = customKey(configId, options, keys),
) : ModelSource, ProviderAdmin, ProviderPlugin {
    override val images: ImageGeneration get() = CompatibleImages(http)
    override val id = CUSTOM_PROVIDERS + configId
    override val name = options.name ?: configId
    private val ownKeys = listOf(keys.store(keyAccount(configId)), keys.reference(keyAccount(configId)))
    private val oldKeys = listOf(keys.store(configId), keys.store("custom-$configId"), keys.reference(configId), keys.reference("custom-$configId"))

    /**
     * Whether the owner must enter this provider's key again: an earlier version saved one (which took precedence over the
     * shared `OPENAI_COMPATIBLE_API_KEY`) and it isn't reused, so the shared variable mustn't take its place unnoticed. Only
     * whether an old account is non-blank is checked; its value is never read into a request. A provider with its own
     * `apiKeyEnv` keeps it, since the owner chose that variable for this provider, and so does one with no key setting.
     */
    private suspend fun needsReentry() = options.apiKeyRequired && options.apiKeyEnv == null &&
        ownKeys.none { !it.read().isNullOrBlank() } && oldKeys.any { !it.read().isNullOrBlank() }

    override val apiKey: ProviderApiKey? = if (options.apiKeyRequired) object : ProviderApiKey {
        override suspend fun status() = key.status().let { if (needsReentry()) it.copy(configured = false) else it }
        override suspend fun save(value: String) = key.save(value)
    } else null
    override val definition = PluginDefinition("kinuvo.provider.$configId", name)
    override val providerAdmins get() = listOf(this)
    private val http = providerHttpClient(endpoint(options.baseUrl.orEmpty()), { if (needsReentry()) null else key.resolve() }, options.apiKeyRequired, engine)
    private val client = CompatibleClient(KoogHttpClient.fromKtorClient(configId, KotlinLogging.logger(configId), http))
    private val executor = koogExecutor(client)

    override suspend fun availability(model: String) = if (needsReentry())
        CapabilityState.unavailable("Enter this provider's API key again in Settings → Model providers", "needs_api_key")
    else if (options.apiKeyRequired && !key.status().configured)
        CapabilityState.unavailable("Set an API key in Settings → Model providers, or ${options.apiKeyEnv ?: "OPENAI_COMPATIBLE_API_KEY"} on the Server", "needs_api_key") else CapabilityState()

    override suspend fun models(): List<ModelInfo> {
        if (options.models.isNotEmpty()) return options.models
        return discoverCompatibleModels(http)
    }

    override fun fileTypes(model: ModelInfo?): Set<String> = emptySet()
    override fun model(config: AgentConfig) = model(config, null)
    override fun model(config: AgentConfig, info: ModelInfo?): AgentModel {
        val metadata = info ?: options.models.find { it.id == config.model } ?: ModelInfo(config.model)
        return AgentModel(executor, metadata.llModel(LLMProvider.OpenAI, listOf(LLMCapability.OpenAIEndpoint.Completions)),
            attachments = attachments, replayReasoning = false)
    }

    override suspend fun close() { executor.close(); http.close() }
}

internal fun endpoint(value: String): String {
    require(value.isNotBlank()) { "Set baseUrl for the OpenAI-compatible provider" }
    val url = Url(value)
    require(url.protocol == URLProtocol.HTTP || url.protocol == URLProtocol.HTTPS) { "Model provider baseUrl must use HTTP or HTTPS" }
    require(url.user.isNullOrEmpty() && url.password.isNullOrEmpty() && url.parameters.isEmpty() && url.fragment.isEmpty()) { "Model provider baseUrl cannot contain credentials, a query, or a fragment" }
    return value.trimEnd('/') + "/"
}

internal fun providerHttpClient(baseUrl: String, key: suspend () -> String?, required: Boolean, engine: HttpClientEngine) = HttpClient(engine) {
    defaultRequest { url(baseUrl); contentType(ContentType.Application.Json) }
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; explicitNulls = false }) }
    install(SSE)
    install(HttpTimeout) { requestTimeoutMillis = 15 * 60_000L; socketTimeoutMillis = 5 * 60_000L }
    install(createClientPlugin("ProviderAuth") {
        on(Send) { request ->
            val token = key()?.takeIf { it.isNotBlank() }
            check(!required || token != null) { "Set an API key for this model provider on the Server" }
            if (token != null) request.bearerAuth(token)
            proceed(request)
        }
    })
}

internal expect fun providerEngine(): HttpClientEngine

private class CompatibleClient(http: KoogHttpClient) : OpenAILLMClient(
    httpClient = http,
    settings = OpenAIClientSettings(chatCompletionsPath = "chat/completions", modelsPath = "models"),
    toolsConverter = RawSchemaAwareGenerator(),
) {
    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>) =
        super.execute(prompt.groupAssistants(), model, tools)
    override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>) =
        super.executeStreaming(prompt.groupAssistants(), model, tools)
}

private fun Prompt.groupAssistants() = withMessages { messages -> buildList {
    messages.forEach { message ->
        val previous = lastOrNull()
        if (previous is Message.Assistant && message is Message.Assistant) {
            removeAt(lastIndex)
            add(previous.copy(parts = previous.parts + message.parts))
        } else add(message)
    }
} }

private suspend fun discoverCompatibleModels(http: HttpClient): List<ModelInfo> {
    val response = http.get("models")
    check(response.status.isSuccess()) { "Model discovery failed (${response.status.value})" }
    return Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("data").jsonArray
        .map { val m = it.jsonObject; val architecture = m["architecture"] as? JsonObject
            ModelInfo(m.getValue("id").jsonPrimitive.content,
                input = (architecture?.get("input_modalities") as? JsonArray)?.map { it.jsonPrimitive.content },
                output = (architecture?.get("output_modalities") as? JsonArray)?.map { it.jsonPrimitive.content }) }.distinctBy { it.id }.sortedBy { it.id }
}

/** The custom providers saved in the Server's config, with the endpoints the owner adds; each is a source and admin sharing its ID. */
class CompatibleEndpoints internal constructor(private val keys: ProviderKeys, private val configs: CustomProviderStore,
    private val attachments: ((Attachment) -> ByteArray)?, saved: Map<String, ModelProviderConfig>) : ProviderPlugin, CustomEndpoints {
    override val definition = PluginDefinition("kinuvo.custom-endpoints", "Custom providers")
    override val customEndpoints get() = this
    private val lock = Mutex()
    override val providerAdmins: List<ProviderAdmin> get() = installed.value
    val modelSources: List<ModelSource> get() = installed.value
    private val installed = MutableStateFlow(saved.map { (id, options) -> CompatibleProvider(id, options, keys, attachments) })

    override suspend fun discover(params: CustomEndpointParams): List<ModelInfo> {
        val http = providerHttpClient(endpoint(params.baseUrl), { params.apiKey.takeIf { it.isNotBlank() } }, false, providerEngine())
        return try { withTimeoutOrNull(15_000) { discoverCompatibleModels(http) } ?: error("Model discovery timed out") } finally { http.close() }
    }

    override suspend fun save(params: CustomEndpointParams): ProviderRef = lock.withLock {
        require(params.id.matches(Regex("[a-z][a-z0-9-]{0,63}"))) { "Use a lowercase provider ID, letters, numbers and hyphens." }
        require(configs.customProviders()[params.id] == null) { "That provider ID is already in use." }
        val options = ModelProviderConfig(name = params.id, baseUrl = endpoint(params.baseUrl), apiKeyRequired = params.apiKey.isNotBlank(),
            models = params.model.takeIf { it.isNotBlank() }?.let { listOf(ModelInfo(it)) }.orEmpty())
        val provider = CompatibleProvider(params.id, options, keys, attachments)
        try {
            if (params.apiKey.isNotBlank()) provider.apiKey?.save(params.apiKey)
            configs.saveCustomProvider(params.id, options)
            installed.value += provider
        } catch (e: Throwable) { provider.close(); throw e }
        ProviderRef(provider.id)
    }

    override suspend fun close() { installed.value.forEach { it.close() } }
}
