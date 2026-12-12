package kinuvo.server.jvm

import kinuvo.protocol.provider.ProviderOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.plugin.ProviderPlugin
import kinuvo.server.plugin.toolSpec
import kinuvo.testing.harness.*

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.InstructionSection
import kinuvo.server.plugin.PluginTools
import kinuvo.server.plugin.RunContext
import kinuvo.server.plugin.Tool
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.*
import kinuvo.protocol.model.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kinuvo.client.KinuvoClient
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kinuvo.server.providers.ModelProvider
import kinuvo.server.providers.ModelProviders

private class PluginsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val released = mutableListOf<AgentId>()

    inner class PluginFixture : ProviderPlugin, TestModelProvider {
        override val definition = kinuvo.protocol.plugin.PluginDefinition("test.pluginstest.1", "Test")
        override val id = "fake"
        override val providerAdmins get() = listOf(this)
        override suspend fun models() = listOf(ModelInfo("plugin-model", "Plugin model"))
        override fun model(config: AgentConfig) = scriptedModel { _, tools ->
            flowOf(StreamFrame.TextDelta(tools.joinToString { it.name }), StreamFrame.End())
        }
        override suspend fun prepare(run: RunContext, activate: Boolean) = PluginTools(listOf(object : Tool {
            override val descriptor = toolSpec("ping", "ping")
            override suspend fun execute(args: JsonObject) = "pong"
        }), listOf("half up"))
        override suspend fun instructions(agent: Agent) = InstructionSection("Fake", "Plugin section")
        override suspend fun release(agentId: AgentId) { released += agentId }
    }
    val plugin = PluginFixture()
}

val PluginsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { PluginsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("authenticated clients discover installed plugin models") {
            with(it) {
                val harness = JvmAgentRuntime(home = Path(temporaryDirectories.create("plugin-model-list").toString()), providers = ModelProviders.of(plugin), plugins = listOf(plugin))
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                val client = KinuvoClient("ws://127.0.0.1:$port/ws", "test", pairingCode = server.auth.currentPairingCode())
                try {
                    client.connect()
                    val catalog = client.call(ProviderOperations.Models, ModelsParams())
                    assertEquals(listOf("fake"), catalog.providers.map { it.id })
                    assertEquals("plugin-model", catalog.providers.single().models.single().id)
                } finally { client.close(); server.stop() }
            }
        }

        test("plugins contribute models tools and instructions") {
            with(it) {
                val harness = JvmAgentRuntime(home = Path(temporaryDirectories.create("harness-plugins").toString()), providers = ModelProviders.of(plugin), plugins = listOf(plugin))
                val agent = harness.store.agents().single().let { it.copy(config = it.config.copy(provider = "fake", tools = emptyList())) }
                val session = harness.newSession(agent)
                val started = harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.Started>().single()
                assertTrue("Plugin section" !in started.instructions)

                val events = harness.composer.runner(agent, session.id).run(session.id, "hi").toList()
                assertTrue(harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.Context>().any { "## Fake\n\nPlugin section" in it.content })
                assertTrue(events.any { it is kinuvo.protocol.session.AgentEvent.Warning && it.message == "half up" })
                assertEquals("ping", harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.AssistantMessage>().single().text)

                harness.release(agent)
                assertEquals(listOf(agent.id), released)
            }
        }

        test("unknown provider is reported") {
            with(it) {
                val harness = JvmAgentRuntime(home = Path(temporaryDirectories.create("harness-plugins").toString()), providers = ModelProviders.of(plugin), plugins = listOf(plugin))
                val agent = harness.store.agents().single()
                val error = runCatching { harness.composer.runner(agent) }.exceptionOrNull()
                assertTrue("No model provider 'codex'" in error?.message.orEmpty())
            }
        }
    }
}
