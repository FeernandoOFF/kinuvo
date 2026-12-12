package kinuvo.server

import kinuvo.sources.Sources
import kinuvo.sources.system
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.AgentConfig
import kinuvo.harness.builtin.AgentModel
import kinuvo.server.store.AgentFiles
import kinuvo.server.store.FileStore
import kinuvo.server.plugin.deleteTree
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.*
import kinuvo.server.providers.ModelProvider

private class ProviderIdTestFixture {
    fun provider(id: String) = object : TestModelProvider {
        override val id = id
        override fun model(config: AgentConfig): AgentModel = error("Not used")
    }
}

val ProviderIdTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ProviderIdTestFixture() } asContextForEach {
        test("a bare custom key finds its prefixed provider unless a built in has it") {
            with(it) {
                val runtime = RuntimeFixture(providers = listOf(provider("openai"), provider("custom/openai"), provider("custom/lmstudio"))).runtime()
                assertEquals("custom/lmstudio", runtime.providerId("lmstudio"))
                assertEquals("openai", runtime.providerId("openai"))
                assertEquals("custom/openai", runtime.providerId("custom/openai"))
                runtime.requireModelProvider("lmstudio")
                assertFails { runtime.requireModelProvider("missing") }
            }
        }

        test("agents of a custom provider that replaced a built in one keep it once") {
            with(it) {
                val files = AgentFiles(Path(SystemTemporaryDirectory, "kinuvo-test-${Random.nextLong().toULong().toString(16)}"))
                try {
                    val store = FileStore(files, Sources.system())
                    val agent = store.agents().single().let { store.saveConfig(it, it.config.copy(provider = "openai")) }
                    val providers = listOf(provider("openai"), provider("custom/openai"))
                    claimShadowedProviders(files, store, providers)
                    assertEquals("custom/openai", store.agents().single().config.provider)
                    store.saveConfig(agent, agent.config.copy(provider = "openai"))
                    claimShadowedProviders(files, store, providers)
                    assertEquals("openai", store.agents().single().config.provider)
                } finally { deleteTree(files.home) }
            }
        }
    }
}
