@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package kinuvo.server

import kinuvo.protocol.provider.ProviderOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.server.rpc.serverRoutes
import kinuvo.server.plugin.toolSpec
import kinuvo.harness.AgentConfig
import kinuvo.harness.AgentDoc
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.McpManagement
import kinuvo.server.devices.*
import kinuvo.server.reflection.*
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.builtin.*
import kinuvo.server.plugin.Tool
import kinuvo.protocol.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.model.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.session.*
import kinuvo.protocol.usage.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.JsonObject
import kotlin.test.*
import kinuvo.server.providers.ModelProvider

private class RuntimeDependenciesTestFixture {

}

val RuntimeDependenciesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RuntimeDependenciesTestFixture() } asContextForEach {
        test("runs use injected documents store catalog and web fetch", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fixture = RuntimeFixture()
                    fixture.documents[AgentDoc.Soul] = "Injected soul"
                    var fetched = false
                    fixture.fetch = { object : Tool {
                        override val descriptor = toolSpec("web_fetch", "Injected fetch")
                        override suspend fun execute(args: JsonObject): String { fetched = true; return "Injected page" }
                    } }
                    val model = scriptedModel { prompt, tools ->
                        val instructions = prompt.messages.filterIsInstance<Message.System>().firstOrNull()?.textContent().orEmpty()
                        val history = prompt.messages
                        assertTrue("Injected soul" in instructions)
                        assertEquals(setOf("memory", "web_fetch").map { it }.toSet(), tools.map { it.name }.toSet())
                        when (history.toolResults.size) {
                            0 -> flowOf(StreamFrame.ToolCallComplete("memory", "memory", """{"action":"add","target":"memory","content":"Injected memory"}"""), StreamFrame.End())
                            1 -> flowOf(StreamFrame.ToolCallComplete("fetch", "web_fetch", "{}"), StreamFrame.End())
                            else -> flowOf(StreamFrame.TextDelta("Done"), StreamFrame.End())
                        }
                    }
                    val runtime = fixture.runtime(model)
                    val agent = fixture.agent.copy(config = fixture.agent.config.copy(tools = listOf("memory", "web_fetch"), approvals = "full"))
                    try {
                        val session = runtime.newSession(agent)
                        runtime.composer.runner(agent, session.id).run(session.id, "Go").toList()
                        assertEquals("- Injected memory", fixture.documents[AgentDoc.Memory]?.trim())
                        assertTrue(fetched)
                        assertTrue(fixture.catalogReads > 0)
                        assertEquals("Done", fixture.transcripts.entries(agent.id, session.id).filterIsInstance<SessionEntry.AssistantMessage>().single().text)
                    } finally { runtime.close() }
                }
            }
        }

        test("reflection uses injected progress and does not repeat completed work", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val fixture = RuntimeFixture()
                    var requests = 0
                    val runtime = fixture.runtime(scriptedModel { _, _ -> requests++; flowOf(StreamFrame.End()) })
                    val agent = fixture.agent.copy(config = fixture.agent.config.copy(tools = listOf("memory")))
                    val session = runtime.newSession(agent)
                    runtime.store.append(agent.id, session.id, SessionEntry.UserMessage("Remember"))
                    val reflector = Reflector(runtime, backgroundScope, { false })
                    try {
                        reflector.reflect(agent, session.id)
                        assertTrue(session.id in fixture.progress)
                        val after = requests
                        reflector.reflect(agent, session.id)
                        assertEquals(after, requests)
                    } finally { runtime.close() }
                }
            }
        }

        test("resource owner releases every plugin and closes once even when cancelled", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val actions = mutableListOf<String>()
                    val first = object : ServerPlugin {
                        override val definition = kinuvo.protocol.plugin.PluginDefinition("test.runtimedependenciestest.1", "Test")
                        override suspend fun release(agentId: AgentId) { actions += "release first"; error("Release failed") }
                        override suspend fun close() { actions += "close first"; yield(); error("Close failed") }
                    }
                    val second = object : ServerPlugin {
                        override val definition = kinuvo.protocol.plugin.PluginDefinition("test.runtimedependenciestest.2", "Test")
                        override suspend fun release(agentId: AgentId) { actions += "release second" }
                        override suspend fun close() { actions += "close second"; yield() }
                    }
                    val owner = ServerResources(listOf(first, second, first)) { actions += "close network" }
                    assertFailsWith<IllegalStateException> { owner.release(AgentId("test")) }
                    val closing = launch(start = CoroutineStart.UNDISPATCHED) { owner.close() }
                    closing.cancelAndJoin()
                    owner.close()
                    owner.release(AgentId("test"))
                    assertEquals(listOf("release first", "release second", "close first", "close second", "close network"), actions)
                }
            }
        }

        test("active protocol requests finish before resources close", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val entered = CompletableDeferred<Unit>()
                    val actions = mutableListOf<String>()
                    val provider = object : TestModelProvider {
                        override val id = "test"
                        override suspend fun models(): List<ModelInfo> {
                            entered.complete(Unit)
                            try { awaitCancellation() } finally { actions += "request stopped" }
                        }
                        override fun model(config: AgentConfig): AgentModel = error("Not used")
                    }
                    val fixture = RuntimeFixture(providers = listOf(provider), closeNetwork = { actions += "resources closed" })
                    val peers = object : PeerRegistry {
                        override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
                        override fun toolDevices() = emptyList<ToolDevice>()
                        override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "test"
                    }
                    val requests = kotlinx.coroutines.channels.Channel<Frame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                    val responses = kotlinx.coroutines.channels.Channel<Frame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                    val connection = object : FrameConnection {
                        override val incoming = requests.receiveAsFlow()
                        override suspend fun send(frame: Frame) { responses.send(frame) }
                        override suspend fun close() { requests.close(); responses.close() }
                    }
                    val server = ServerRuntime(fixture.runtime(), peers, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
                    server.start()
                    val serving = launch { server.serve(connection) }
                    try {
                        requests.send(Frame.Request("connect", ConnectionOperations.Connect.name, ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("test"))))
                        assertTrue(assertIs<Frame.Response>(responses.receive()).ok)
                        requests.send(Frame.Request("models", ProviderOperations.Models.name, ProtocolJson.encodeToJsonElement(ModelsParams.serializer(), ModelsParams())))
                        entered.await()
                        server.close()
                        serving.join()
                        assertEquals(listOf("request stopped", "resources closed"), actions)
                    } finally { server.close(); serving.cancelAndJoin() }
                }
            }
        }

        test("server work finishes before owned resources close", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val collecting = CompletableDeferred<Unit>()
                    val actions = mutableListOf<String>()
                    val state = kotlinx.coroutines.flow.MutableStateFlow<Usage?>(null)
                    val provider = object : TestModelProvider {
                        override val id = "test"
                        override val usage = object : kotlinx.coroutines.flow.StateFlow<Usage?> by state {
                            override suspend fun collect(collector: kotlinx.coroutines.flow.FlowCollector<Usage?>): Nothing {
                                collecting.complete(Unit)
                                try { state.collect(collector) } finally { actions += "work stopped" }
                            }
                        }
                        override fun model(config: AgentConfig): AgentModel = error("Not used")
                    }
                    val fixture = RuntimeFixture(providers = listOf(provider), closeNetwork = { actions += "resources closed" })
                    val peers = object : PeerRegistry {
                        override suspend fun authenticate(device: String, token: String?, pairingCode: String?): String? = null
                        override fun toolDevices() = emptyList<ToolDevice>()
                        override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "test"
                    }
                    val server = ServerRuntime(fixture.runtime(), peers, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
                    server.start()
                    collecting.await()
                    server.close()
                    server.close()
                    assertEquals(listOf("work stopped", "resources closed"), actions)
                }
            }
        }

        test("failed start closes resources and cannot restart", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var closes = 0
                    val management = object : McpManagement by McpManagement.Unavailable {
                        override fun onSignInNeeded(listener: suspend (agentId: AgentId, server: String) -> Unit) { error("Start failed") }
                    }
                    val plugin = object : ServerPlugin {
                        override val definition = kinuvo.protocol.plugin.PluginDefinition("test.runtimedependenciestest.3", "Test")
                        override val mcp = management
                        override suspend fun close() { closes++ }
                    }
                    val fixture = RuntimeFixture(listOf(plugin), closeNetwork = { closes++ })
                    val server = ServerRuntime(fixture.runtime(), object : PeerRegistry {
                        override suspend fun authenticate(device: String, token: String?, pairingCode: String?): String? = null
                        override fun toolDevices() = emptyList<ToolDevice>()
                        override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "test"
                    }, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
                    assertFailsWith<IllegalStateException> { server.start() }
                    server.close()
                    assertEquals(2, closes)
                    assertFailsWith<IllegalStateException> { server.start() }
                }
            }
        }
    }
}
