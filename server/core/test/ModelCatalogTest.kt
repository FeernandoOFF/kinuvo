package kinuvo.server

import kinuvo.sources.system

import kinuvo.sources.Sources

import kinuvo.testing.fixedSources
import kinuvo.testing.testClock

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.AgentConfig
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.server.plugin.ProviderPlugin
import kinuvo.testing.harness.*

import kinuvo.harness.builtin.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.model.*
import kinuvo.protocol.plugin.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.io.files.Path
import kotlinx.serialization.json.*
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.uuid.Uuid
import kinuvo.server.store.AgentFiles
import kotlin.test.*
import kinuvo.server.providers.ModelProvider

private class ModelCatalogTestFixture {
    val home = Path(SystemTemporaryDirectory, "model-catalog-${Uuid.random()}")

    fun cleanup() = kinuvo.server.plugin.deleteTree(home)
}

val ModelCatalogTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ModelCatalogTestFixture() } closeWith { cleanup() } asContextForEach {
        test("runner passes resolved metadata to the provider") {
            with(it) {
                val expected = ModelInfo("resolved", reasoning = emptyList(), input = listOf("text"), tools = false, context = 8192)
                var received: ModelInfo? = null
                val plugin = object : TestModelProvider, ProviderPlugin {
                    override val definition = kinuvo.protocol.plugin.PluginDefinition("test.modelcatalogtest.1", "Test")
                    override val id = "test"
                    override val providerAdmins get() = listOf(this)
                    override suspend fun models() = listOf(expected)
                    override fun model(config: AgentConfig): AgentModel = error("Metadata was not passed")
                    override fun model(config: AgentConfig, info: ModelInfo?): AgentModel {
                        received = info
                        return scriptedModel { _, _ -> emptyFlow() }
                    }
                }
                val harness = testRuntime(ServerInstallation.assemble(AgentFiles(Path(home, "installation")), plugins = listOf(plugin), modelSources = { listOf(plugin) }, sources = Sources.system(), database = inMemoryDatabase), { listOf(plugin) })
                try {
                    val original = harness.store.agents().single()
                    val agent = harness.store.saveConfig(original, AgentConfig(provider = "test", model = "resolved"))
                    harness.composer.runner(agent)
                    assertEquals(expected.copy(tier = ModelTier.NoTools), received)
                } finally { harness.close() }
            }
        }

        test("catalog fills the tier without replacing a declared one") {
            with(it) {
                val plugin = object : TestModelProvider {
                    override val id = "tiers"
                    override fun model(config: AgentConfig) = scriptedModel { _, _ -> emptyFlow() }
                    override suspend fun models() = listOf(ModelInfo("qwen2.5-7b"), ModelInfo("no-tools", tools = false), ModelInfo("big-one"),
                        ModelInfo("declared", tier = ModelTier.Micro), ModelInfo("on-device", context = 8192, location = ExecutionLocation.ServerHost))
                }
                val tiers = ModelCatalog(Path(home, "tiers.json"), listOf(plugin), { error("No metadata needed") }, testClock, fixedSources().dispatchers.io).list().providers.single().models.associate { it.id to it.tier }
                assertEquals(mapOf("qwen2.5-7b" to ModelTier.Small, "no-tools" to ModelTier.NoTools, "big-one" to ModelTier.Frontier,
                    "declared" to ModelTier.Micro, "on-device" to ModelTier.Small), tiers)
            }
        }

        test("models carry their providers availability") {
            with(it) {
                val plugin = object : TestModelProvider {
                    override val id = "local"
                    override fun model(config: AgentConfig) = scriptedModel { _, _ -> emptyFlow() }
                    override suspend fun models() = listOf(ModelInfo("downloaded"), ModelInfo("missing"))
                    override suspend fun availability(model: String) = if (model == "missing") CapabilityState.unavailable("Download it", "not-downloaded") else CapabilityState()
                }
                val models = ModelCatalog(Path(home, "availability.json"), listOf(plugin), { error("No metadata needed") }, testClock, fixedSources().dispatchers.io).list().providers.single().models
                assertEquals(mapOf("downloaded" to true, "missing" to false), models.associate { it.id to it.state.actionable })
            }
        }

        test("discovery owns availability and metadata only fills missing fields") {
            with(it) {
                val file = Path(home, "catalog.json")
                val plugin = object : TestModelProvider {
                    override val id = "subscription"
                    override val name = "Subscription"
                    override val catalogId = "lab"
                    override fun model(config: AgentConfig) = scriptedModel { _, _ -> emptyFlow() }
                    override suspend fun models() = listOf(ModelInfo("available", reasoning = listOf("high"), context = 123), ModelInfo("new-private"))
                }
                val metadata = Json.parseToJsonElement("""{"lab":{"models":{
                    "available":{"name":"Friendly","reasoning_options":[{"type":"effort","values":["low"]}],"limit":{"context":999},"modalities":{"input":["text","image"]}},
                    "unavailable":{"name":"Never selectable"}
                }}}""").jsonObject
                val catalog = ModelCatalog(file, listOf(plugin), { metadata }, testClock, fixedSources().dispatchers.io)
                val result = catalog.list().providers.single()
                assertEquals(listOf("available", "new-private"), result.models.map { it.id })
                assertEquals("Friendly", result.models.first().name)
                assertEquals(listOf("high"), result.models.first().reasoning)
                assertEquals(123, result.models.first().context)
                assertEquals(listOf("text", "image"), result.models.first().input)
                assertFalse(result.stale)
            }
        }

        test("cache survives restart and failed refresh without leaking provider errors") {
            with(it) {
                val file = Path(home, "cache.json")
                var now = 1_000_000L
                var calls = 0
                var failing = false
                val plugin = object : TestModelProvider {
                    override val id = "local"
                    override fun model(config: AgentConfig) = scriptedModel { _, _ -> emptyFlow() }
                    override suspend fun models(): List<ModelInfo> {
                        calls++
                        if (failing) error("secret-provider-response")
                        return listOf(ModelInfo("custom"))
                    }
                }
                fun catalog() = ModelCatalog(file, listOf(plugin), { error("No metadata needed") }, { now }, fixedSources().dispatchers.io)
                assertEquals("custom", catalog().list().providers.single().models.single().id)
                failing = true
                val restored = catalog()
                assertFalse(restored.list().providers.single().stale)
                assertEquals(1, calls)
                now += 3_600_001
                val stale = restored.list().providers.single()
                assertTrue(stale.stale)
                assertEquals("custom", stale.models.single().id)
                assertFalse("secret-provider-response" in stale.warning.orEmpty())
                restored.list()
                assertEquals(2, calls, "Failures are throttled")
                restored.list(refresh = true)
                assertEquals(3, calls, "Explicit refresh retries")
            }
        }
    }
}
