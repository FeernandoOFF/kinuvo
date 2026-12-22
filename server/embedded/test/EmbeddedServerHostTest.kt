package kinuvo.server.embedded

import kinuvo.protocol.provider.ProviderOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.harness.AgentConfig
import kinuvo.harness.AgentDoc
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.ProviderApiKey
import kinuvo.server.plugin.ProviderAuth
import kinuvo.server.plugin.deleteTree
import app.cash.turbine.testIn
import app.cash.turbine.turbineScope
import kotlin.time.Duration.Companion.seconds
import kinuvo.server.devices.*
import kinuvo.server.screens.*
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
import kinuvo.server.store.*
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.computer.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.model.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.tool.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.serialization.encodeToString
import kotlin.test.*
import kotlin.uuid.Uuid
import kinuvo.server.providers.ModelProvider

private class EmbeddedServerHostTestFixture {
    val home = Path(SystemTemporaryDirectory, "kinuvo-local-${Uuid.random()}")
    val seen = mutableListOf<List<Message>>()
    val offered = mutableListOf<List<String>>()
    inner class ProviderFixture : TestModelProvider  {
        override val id = "test"
        override suspend fun models() = listOf(ModelInfo("local"))
        override fun model(config: AgentConfig) = scriptedModel { prompt, tools ->
            val history = prompt.messages
            seen += history
            offered += tools.map { it.name }
            val user = history.filterIsInstance<Message.User>().last()
            when {
                user.textContent() == "remember tea" && history.last() is Message.User && history.toolResults.isEmpty() && tools.isNotEmpty() ->
                    flowOf(StreamFrame.ToolCallComplete("remember", "memory", """{"action":"add","target":"user","content":"Prefers tea"}"""), StreamFrame.End())
                history.toolResults.isNotEmpty() -> flowOf(StreamFrame.TextDelta("Saved."), StreamFrame.End())
                else -> flowOf(StreamFrame.TextDelta("Reply."), StreamFrame.End())
            }
        }
    }
    val provider = ProviderFixture()

    fun cleanup() { deleteTree(home) }

    suspend fun client(server: EmbeddedServerHost) = KinuvoClient("local://kinuvo", "test", token = server.token, transport = DirectTransport(server.runtime.operations, server.token, backgroundScoped = true)).also { it.connect() }

    suspend fun run(client: KinuvoClient, id: String, text: String): List<SessionChange> {
        lateinit var changes: List<SessionChange>
        turbineScope {
            client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), SessionId(id)))
            val updates = client.events(SessionOperations.Updates).filter { it.sessionId.value == id }.map { it.change }.testIn(this, 10.seconds)
            client.call(ChatOperations.Send, SendParams(AgentId("default"), SessionId(id), text))
            changes = buildList { do { add(updates.awaitItem()) } while (((last() as? SessionChange.Run)?.event as? AgUiEvent.RunFinished)?.outcome != RunOutcome.Success()) }
            updates.cancel()
        }
        return changes
    }
}

val EmbeddedServerHostTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { EmbeddedServerHostTestFixture() } closeWith { cleanup() } asContextForEach {
        test("failed fresh installation closes plugins once") {
            with(it) {
                var closes = 0
                val plugin = object : ServerPlugin {
                    override val definition = kinuvo.protocol.plugin.PluginDefinition("test.localservertest.1", "Test")
                    override suspend fun close() { closes++ }
                }
                val failing = object : TestModelProvider by provider {
                    override suspend fun models(): List<ModelInfo> = throw CancellationException("Discovery cancelled")
                }
                assertFailsWith<CancellationException> { EmbeddedServerHost.create(home, listOf(failing), listOf(plugin), modelSources = { listOf(provider) }) }
                assertEquals(1, closes)
            }
        }

        test("fresh installation keeps the default model before sign in") {
            with(it) {
                val signedOut = object : TestModelProvider by provider {
                    override suspend fun models(): List<ModelInfo> = error("No login")
                }
                val server = EmbeddedServerHost.create(home, listOf(signedOut), modelSources = { listOf(provider) })
                try {
                    val config = server.runtime.harness.store.agents().single().config
                    assertEquals(provider.id, config.provider)
                    assertEquals(AgentConfig().model, config.model)
                } finally { server.close() }
            }
        }

        test("cancelled fresh installation finishes plugin cleanup") {
            with(it) {
                withTimeout(10_000) {
                    var closes = 0
                    val discovering = CompletableDeferred<Unit>()
                    val plugin = object : ServerPlugin {
                        override val definition = kinuvo.protocol.plugin.PluginDefinition("test.localservertest.2", "Test")
                        override suspend fun close() { yield(); closes++ }
                    }
                    val waiting = object : TestModelProvider by provider {
                        override suspend fun models(): List<ModelInfo> { discovering.complete(Unit); awaitCancellation() }
                    }
                    val creation = launch { EmbeddedServerHost.create(home, listOf(waiting), listOf(plugin), modelSources = { listOf(provider) }) }
                    discovering.await()
                    creation.cancelAndJoin()
                    assertEquals(1, closes)
                }
            }
        }

        test("the phone running the server is its own computer") {
            with(it) {
                withTimeout(10_000) {
                    val server = EmbeddedServerHost.create(home, listOf(provider), continuous = true, modelSources = { listOf(provider) })
                    val client = KinuvoClient("local://kinuvo", "Pixel", token = server.token, transport = DirectTransport(server.runtime.operations, server.token, backgroundScoped = true),
                        deviceTools = { setOf(DeviceToolKind.Computer) }, computer = { ComputerResult(DeviceToolStatus.Ready, screen = ComputerScreen("a1", 10, 20, app = "com.example")) })
                    try {
                        client.connect()
                        client.setActive(false)
                        val computers = server.runtime.harness.computers
                        assertEquals(listOf("Pixel" to true), computers.list().map { it.name to it.available })
                        assertEquals("com.example", computers.all().single().perform(ComputerRequest()).screen?.app)
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("erasing the home makes the next creation a fresh install") {
            with(it) {
                withTimeout(10_000) {
                    var server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                    var client = client(server)
                    val id = client.call(SessionOperations.Create, AgentRef(AgentId("default"))).id
                    run(client, id.value, "remember tea")
                    assertEquals("- Prefers tea\n", FileAgentDocs(AgentFiles(home)).read(AgentId("default"), AgentDoc.UserNotes))
                    client.close()
                    server.close()

                    eraseEmbeddedHome(home)
                    assertTrue(AgentFiles(home).home.children().isEmpty())

                    server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                    client = client(server)
                    try {
                        assertTrue(client.call(SessionOperations.List, SessionsParams(AgentId("default"))).sessions.isEmpty())
                        assertEquals("", FileAgentDocs(AgentFiles(home)).read(AgentId("default"), AgentDoc.UserNotes))
                        assertEquals(listOf(AgentId("default")), server.runtime.harness.store.agents().map { it.id })
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("memory and sessions survive server recreation") {
            with(it) {
                withTimeout(10_000) {
                    var server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                    var client = client(server)
                    try {
                        assertEquals("test", client.call(AgentOperations.Get, AgentRef(AgentId("default"))).settings.provider)
                        val id = client.call(SessionOperations.Create, AgentRef(AgentId("default"))).id
                        val updates = run(client, id.value, "remember tea")
                        val entries = updates.filterIsInstance<SessionChange.Entry>().map { it.entry }
                        assertTrue(entries.any { it is SessionEntry.ToolResult && !it.isError })
                        assertEquals("Saved.", entries.filterIsInstance<SessionEntry.AssistantMessage>().last().text)
                        assertEquals("- Prefers tea\n", FileAgentDocs(AgentFiles(home)).read(AgentId("default"), AgentDoc.UserNotes))
                        client.close()
                        server.close()
                        server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                        client = client(server)
                        assertTrue(client.call(SessionOperations.List, SessionsParams(AgentId("default"))).sessions.any { it.id == id })
                        val second = client.call(SessionOperations.Create, AgentRef(AgentId("default"))).id
                        run(client, second.value, "what do I prefer?")
                        assertTrue(seen.last().filterIsInstance<Message.System>().last().textContent().contains("Prefers tea"))
                        assertFalse(seen.last().filterIsInstance<Message.User>().any { it.textContent() == "remember tea" })
                        assertFailsWith<IllegalStateException> { client.call(ChatOperations.Send, SendParams(AgentId("default"), SessionId("missing"), "hello")) }
                        assertFailsWith<IllegalStateException> { client.call(SessionOperations.Configure, ConfigureSessionParams(AgentId("default"), second, SessionSettings(provider = "cloud", model = "x"))) }
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("pending approval survives client replacement and an approved run finishes in the background") {
            with(it) {
                withTimeout(10_000) {
                    val server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                    var client = client(server)
                    try {
                        val id = client.call(SessionOperations.Create, AgentRef(AgentId("default"))).id
                        client.call(SessionOperations.Configure, ConfigureSessionParams(AgentId("default"), id, SessionSettings(approvals = "strict")))
                        client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), id))
                        val request = async(start = CoroutineStart.UNDISPATCHED) {
                            client.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }.first()
                        }
                        client.call(ChatOperations.Send, SendParams(AgentId("default"), id, "remember tea"))
                        val approval = request.await()
                        assertEquals("", FileAgentDocs(AgentFiles(home)).read(AgentId("default"), AgentDoc.UserNotes))
                        val queued = client.call(ChatOperations.Send, SendParams(AgentId("default"), id, "again"))
                        client.call(ChatOperations.CancelQueued, CancelQueuedParams(AgentId("default"), id, queued.runId.value))
                        val previous = client
                        client = client(server)
                        previous.dispose()
                        assertEquals(SessionStatus.Waiting, client.call(SessionOperations.Get, SessionParams(AgentId("default"), id)).status)
                        assertTrue(client.call(SessionOperations.Respond, RespondParams(id, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                        // An approved run doesn't wait on anyone, so leaving the app lets it finish.
                        client.call(DeviceOperations.Presence, PresenceParams(false))
                        awaitCondition("the run to finish") { client.call(SessionOperations.Get, SessionParams(AgentId("default"), id)).status == SessionStatus.Idle }
                        assertTrue(server.runtime.runActivity.value.steps > 0)
                        assertFalse(client.call(SessionOperations.Respond, RespondParams(id, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("background cancellation does not save unapproved memory") {
            with(it) {
                withTimeout(10_000) {
                    val server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                    val client = client(server)
                    try {
                        val id = client.call(SessionOperations.Create, AgentRef(AgentId("default"))).id
                        client.call(SessionOperations.Configure, ConfigureSessionParams(AgentId("default"), id, SessionSettings(approvals = "strict")))
                        client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), id))
                        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                            client.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }.first()
                        }
                        client.call(ChatOperations.Send, SendParams(AgentId("default"), id, "remember tea"))
                        waiting.await()
                        client.call(DeviceOperations.Presence, PresenceParams(false))
                        assertEquals(SessionStatus.Idle, client.call(SessionOperations.Get, SessionParams(AgentId("default"), id)).status)
                        assertEquals("", FileAgentDocs(AgentFiles(home)).read(AgentId("default"), AgentDoc.UserNotes))
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("offers no tools for features the server lacks") {
            with(it) {
                withTimeout(10_000) {
                    val server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                    val client = client(server)
                    try {
                        run(client, client.call(SessionOperations.Create, AgentRef(AgentId("default"))).id.value, "hi")
                        assertTrue(ToolNames.MEMORY in offered.last())
                        for (local in listOf(ToolNames.ACTIVATE_SKILL, "read_skill_file", ToolNames.SCHEDULE, ToolNames.ARTIFACT))
                            assertFalse(local in offered.last())
                        assertTrue(ToolNames.TASKS in offered.last())
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("advertises device tools and text only input") {
            with(it) {
                withTimeout(10_000) {
                    val server = EmbeddedServerHost.create(home, listOf(provider), modelSources = { listOf(provider) })
                    val client = client(server)
                    try {
                        assertEquals(setOf(ServerFeature.DeviceTools, ServerFeature.Computer, ServerFeature.Knowledge, ServerFeature.Tasks, ServerFeature.Screens, ServerFeature.SessionInbox), client.lastConnect?.capabilities?.features)
                        val offered = client.lastConnect?.capabilities
                        assertFalse(offered.offers(Integration.Exec) || offered.offers(Integration.Secrets) || offered.offers(Integration.Mcp))
                        assertTrue(offered.offers(Integration.Tasks, "local") && offered.offers(Integration.Knowledge, "markdown"))
                        assertTrue(offered.offers(Integration.Tools, "memory") && !offered.offers(Integration.Tools, "run_code"))
                        assertFalse(offered.offers(Integration.Harness, "claude-code"))
                        val refused = assertFailsWith<Exception> { client.call(ExecutionOperations.SaveConnection, HarnessConnection("claude", "Claude Code", ExecutionConnection.ClaudeCode())) }
                        assertTrue("Claude Code isn't available on this Server" in refused.message.orEmpty(), refused.message)
                        assertFalse(offered.offers(Integration.Harness, "codex"))
                        val refusedCodex = assertFailsWith<Exception> { client.call(ExecutionOperations.SaveConnection, HarnessConnection("codex", "Codex", ExecutionConnection.Codex())) }
                        assertTrue("Codex isn't available on this Server" in refusedCodex.message.orEmpty(), refusedCodex.message)
                        val capabilities = client.call(SessionOperations.Capabilities, CapabilitiesParams(AgentId("default")))
                        assertTrue(capabilities.chat.actionable)
                        assertFalse(capabilities.input("image").actionable)
                        assertFalse(capabilities.input("file").actionable)
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("provider sign in hands out a code and reports the result") {
            with(it) {
                withTimeout(10_000) {
                    val approve = CompletableDeferred<Unit>()
                    var signedIn = false
                    val auth = object : ProviderAuth {
                        override suspend fun account() = ProviderAccount(signedIn, "me@example.com".takeIf { signedIn })
                        override suspend fun login(show: (DeviceCode) -> Unit) { show(DeviceCode("https://sign.in", "ABCD", 0)); approve.await(); signedIn = true }
                        override suspend fun logout() { signedIn = false }
                    }
                    val server = EmbeddedServerHost.create(home, listOf(object : TestModelProvider by provider { override val auth = auth }), modelSources = { listOf(provider) })
                    val client = client(server)
                    try {
                        assertEquals(ProviderAccount(false), client.call(ProviderOperations.List, Unit).single().account)
                        val changed = async(start = CoroutineStart.UNDISPATCHED) { client.events(ProviderOperations.ProvidersChanged).first() }
                        assertEquals("ABCD", client.call(ProviderOperations.Login, ProviderRef("test")).code)
                        approve.complete(Unit)
                        assertEquals(ProviderAccount(true, "me@example.com"), changed.await().single().account)
                        client.call(ProviderOperations.Logout, ProviderRef("test"))
                        assertFalse(client.call(ProviderOperations.List, Unit).single().account!!.signedIn)
                    } finally { client.close(); server.close() }
                }
            }
        }

        test("client configures api key and receives only status") {
            with(it) {
                var value = ""
                val key = object : ProviderApiKey {
                    override suspend fun status() = ProviderApiKeyStatus(value.isNotEmpty(), "Test storage", value.isNotEmpty())
                    override suspend fun save(value: String) { keyValue(value) }
                    private fun keyValue(next: String) { value = next }
                }
                val server = EmbeddedServerHost.create(home, listOf(object : TestModelProvider by provider { override val apiKey = key }), modelSources = { listOf(provider) })
                val client = client(server)
                try {
                    assertFalse(client.call(ProviderOperations.List, Unit).single().apiKey!!.configured)
                    val changed = async(start = CoroutineStart.UNDISPATCHED) { client.events(ProviderOperations.ProvidersChanged).first() }
                    client.call(ProviderOperations.ApiKey, SetProviderApiKeyParams("test", "test-key"))
                    assertEquals("test-key", value)
                    val info = changed.await().single()
                    assertTrue(info.apiKey!!.configured)
                    assertFalse(ProtocolJson.encodeToString(info).contains("test-key"))
                    client.call(ProviderOperations.ApiKey, SetProviderApiKeyParams("test", ""))
                    assertFalse(client.call(ProviderOperations.List, Unit).single().apiKey!!.configured)
                } finally { client.close(); server.close(); deleteTree(home) }
            }
        }
    }
}
