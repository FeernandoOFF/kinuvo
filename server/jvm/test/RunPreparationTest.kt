package kinuvo.server.jvm

import kinuvo.testing.server.inMemoryDatabase

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.harness.builtin.NativeExecutionFactory
import kinuvo.harness.builtin.plugin.ModelSource
import kinuvo.harness.ToolSpec
import kinuvo.harness.requiredNames
import ai.koog.agents.core.tools.ToolDescriptor
import kinuvo.server.plugin.SecretProvider
import kinuvo.server.plugin.toolSpec
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.PluginTools
import kinuvo.server.plugin.RunContext
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.testing.harness.*

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.builtin.*
import kinuvo.server.*
import kinuvo.server.store.AgentFiles
import kinuvo.server.plugin.Tool
import kinuvo.plugins.exec.ExecPlugin
import kinuvo.plugins.executor.ExecutorPlugin
import kinuvo.plugins.mcp.McpServerConfig
import kinuvo.plugins.mcp.McpTool
import kinuvo.plugins.mcp.McpPlugin
import kinuvo.protocol.capability.*
import kinuvo.protocol.model.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.secret.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import kotlin.test.*
import kinuvo.server.providers.ModelProvider

private class RunPreparationTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("run-preparation").toFile()
    val seen = mutableListOf<List<String>>()
    var modelsBuilt = 0
    inner class ProviderFixture : TestModelProvider  {
        override val id = "test"
        override suspend fun models() = listOf(
            ModelInfo("tools", tools = true, context = 100_000),
            ModelInfo("text", tools = false),
            ModelInfo("limited", tools = true, toolIds = setOf("ping")),
        )
        override fun accepts(model: String, tool: ToolSpec) =
            tool.name != "ping" || "message" in tool.requiredNames
        override fun model(config: AgentConfig): AgentModel {
            modelsBuilt++
            return scriptedModel { _, tools ->
                seen += tools.map { it.name }
                flowOf(StreamFrame.TextDelta("ok"), StreamFrame.End())
            }
        }
    }
    val provider = ProviderFixture()
    suspend fun harness(plugins: List<ServerPlugin> = emptyList(), providers: List<ModelProvider> = listOf(provider)) =
        AgentRuntime(ServerInstallation.assemble(AgentFiles(Path(home.path)), plugins = plugins, modelProviders = providers, sources = Sources.system(), database = inMemoryDatabase), { NativeExecutionFactory(it, { providers.filterIsInstance<ModelSource>() }) })
    suspend fun agent(harness: AgentRuntime, tools: List<String> = emptyList()) = harness.store.agents().single().let {
        it.copy(config = it.config.copy(provider = "test", model = "tools", tools = tools))
    }
    suspend fun inspect(harness: AgentRuntime, agent: Agent, session: String? = null, settings: SessionSettings? = null) =
        harness.composer.capabilities(agent, session?.let(::SessionId), settings, ServerCapabilities(harness.serverId, harness.features))
}

val RunPreparationTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RunPreparationTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("attachment capabilities combine modalities and endpoint formats") {
            with(it) {
                val provider = object : TestModelProvider {
                    override val id = "test"
                    override suspend fun models() = listOf(ModelInfo("tools", input = listOf("text", "image")))
                    override fun fileTypes(model: ModelInfo?) = setOf("application/pdf")
                    override fun model(config: AgentConfig) = scriptedModel { _, _ -> flowOf(StreamFrame.End()) }
                }
                val harness = harness(providers = listOf(provider))
                try {
                    val agent = agent(harness)
                    val caps = inspect(harness, agent)
                    assertTrue(caps.input("file").actionable)
                    assertEquals(listOf("text", "image"), harness.modelCatalog().providers.single().models.single().input)
                    for (mime in listOf("text/plain", "text/csv", "application/json", "image/png", "application/pdf")) {
                        assertTrue(caps.attachment(mime).actionable, mime)
                    }
                    assertFalse(caps.attachment("application/vnd.openxmlformats-officedocument.wordprocessingml.document").actionable)
                    val withoutAttachments = harness.composer.capabilities(agent, null, null, ServerCapabilities(harness.serverId))
                    assertTrue(ATTACHMENT_MIME_TYPES.none { withoutAttachments.attachment(it).actionable })
                } finally { harness.close() }
            }
        }

        test("built in plugin tools are reported and disabled groups are absent") {
            with(it) {
                val harness = harness(listOf(ExecutorPlugin(Sources.system())))
                try {
                    val agent = agent(harness, listOf("knowledge", "tasks", "run_code"))
                    val session = harness.newSession(agent)
                    val reported = inspect(harness, agent, session.id.value).tools.map { it.identity!!.localId }.toSet()
                    assertEquals(setOf("knowledge", "knowledge_rewrite", "tasks", "run_code"), reported)
                    harness.composer.runner(agent, session.id).run(session.id, "hi").toList()
                    assertEquals(inspect(harness, agent, session.id.value).tools.map { it.id }.toSet(), seen.last().toSet())
                    assertEquals(emptyList(), inspect(harness, agent(harness)).tools)
                } finally { harness.close() }
            }
        }

        test("exec inspection reports all tools without starting backend") {
            with(it) {
                val harness = harness(listOf(ExecPlugin(AgentFiles(Path(home.path)), Sources.system())))
                try {
                    val agent = agent(harness).let { it.copy(config = it.config.copy(exec = "ssh", workspace = listOf("/workspace"))) }
                    val tools = inspect(harness, agent).tools
                    assertEquals(setOf("shell", "read_file", "write_file", "edit_file", "list_files", "process_output", "process_kill"), tools.map { it.identity!!.localId }.toSet())
                    assertTrue(tools.all { it.state.availability == Availability.Unavailable })
                    assertEquals(emptyList(), inspect(harness, agent(harness)).tools)
                    val host = agent.copy(config = agent.config.copy(exec = "host", workspace = listOf(home.path)))
                    val session = harness.newSession(host)
                    assertTrue(inspect(harness, host, session.id.value).tools.all { it.state.support == Support.Unknown })
                    harness.composer.runner(host, session.id).run(session.id, "hi").toList()
                    assertEquals(tools.map { it.id }.toSet(), seen.last().toSet())
                } finally { harness.close() }
            }
        }

        test("mcp discovery is lazy and its cached tools match execution") {
            with(it) {
                val marker = home.resolve("connections")
                val script = home.resolve("mcp.py")
                script.writeText("""
                    import json, sys
                    with open("${marker.path}", "a") as f:
                        f.write("started\n")
                    for line in sys.stdin:
                        request = json.loads(line)
                        if "id" not in request:
                            continue
                        method = request["method"]
                        if method == "initialize":
                            result = {"protocolVersion": request["params"]["protocolVersion"], "capabilities": {"tools": {}}, "serverInfo": {"name": "test", "version": "1"}}
                        elif method == "tools/list":
                            result = {"tools": [{"name": name, "description": name, "inputSchema": {"type": "object", "properties": {"message": {"type": "string"}}, "required": ["message"]}} for name in ["echo", "hidden"]]}
                        else:
                            result = {}
                        print(json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": result}), flush=True)
                """.trimIndent())
                home.resolve("mcp.json").writeText("""{"mcpServers":{"local":{"command":"/usr/bin/python3","args":["${script.path}"],"excludeTools":["hidden"]}}}""")
                val harness = harness(listOf(McpPlugin(AgentFiles(Path(home.path)), Sources.system())))
                try {
                    val agent = agent(harness)
                    val session = harness.newSession(agent)
                    assertEquals(Support.Unknown, inspect(harness, agent, session.id.value).tools.single().state.support)
                    assertFalse(marker.exists())
                    harness.composer.runner(agent, session.id).run(session.id, "hi").toList()
                    assertEquals(listOf("echo"), seen.last())
                    val cached = inspect(harness, agent, session.id.value).tools.single()
                    assertEquals(seen.last().single(), cached.id)
                    assertEquals(Support.Supported, cached.state.support)
                    assertEquals(1, marker.readLines().size)
                    harness.configure(agent, session.id, SessionSettings(model = "limited"))
                    assertEquals(Support.Unsupported, inspect(harness, agent, session.id.value).tools.single().state.support)
                    harness.composer.runner(agent, session.id).run(session.id, "hi").toList()
                    assertEquals(emptyList(), seen.last())
                    assertEquals(1, marker.readLines().size)
                    home.resolve("mcp.json").writeText("""{"mcpServers":{}}""")
                    assertEquals(emptyList(), inspect(harness, agent, session.id.value).tools)
                } finally { harness.close() }
            }
        }

        test("failed mcp contribution stays unavailable without retry during inspection") {
            with(it) {
                val marker = home.resolve("attempts")
                home.resolve("mcp.json").writeText("""{"mcpServers":{"broken":{"command":"/bin/sh","args":["-c","echo started >> ${marker.path}; exit 3"]}}}""")
                val harness = harness(listOf(McpPlugin(AgentFiles(Path(home.path)), Sources.system())))
                try {
                    val agent = agent(harness)
                    val session = harness.newSession(agent)
                    assertEquals(Support.Unknown, inspect(harness, agent, session.id.value).tools.single().state.support)
                    assertFalse(marker.exists())
                    val events = harness.composer.runner(agent, session.id).run(session.id, "hi").toList()
                    assertTrue(events.any { it is AgentEvent.Warning && "MCP server 'broken' unavailable" in it.message })
                    assertEquals(emptyList(), seen.last())
                    assertEquals(Availability.Unavailable, inspect(harness, agent, session.id.value).tools.single().state.availability)
                    assertEquals(1, marker.readLines().size)
                } finally { harness.close() }
            }
        }

        test("mcp inspection does not start commands resolve secrets or request sign in") {
            with(it) {
                val marker = home.resolve("started")
                home.resolve("mcp.json").writeText("""{"mcpServers":{"test":{"command":"/bin/sh","args":["-c","touch ${marker.path}"],"env":{"KEY":"${'$'}{pass://Vault/Item/field}"}},"remote":{"type":"http","url":"https://example.invalid/mcp"}}}""")
                var secretReads = 0
                val secrets = Secrets(listOf(object : SecretProvider {
                    override val scheme = "pass"
                    override val name = "Test"
                    override suspend fun status() = error("Must not inspect secrets")
                    override suspend fun connect(token: String) = error("Must not connect")
                    override suspend fun disconnect() = Unit
                    override suspend fun browse(path: List<String>) = emptyList<SecretEntry>()
                    override suspend fun resolve(uri: String, reason: String): String { secretReads++; error("Must not resolve") }
                }))
                val plugin = McpPlugin(AgentFiles(Path(home.path)), Sources.system(), secrets)
                val harness = harness(listOf(plugin))
                try {
                    val agent = agent(harness)
                    val tools = inspect(harness, agent).tools
                    assertEquals(setOf("test", "remote"), tools.map { it.target }.toSet())
                    assertTrue(tools.all { it.state.support == Support.Unknown })
                    assertFalse(marker.exists())
                    assertEquals(0, secretReads)
                    assertEquals(0, modelsBuilt)
                    home.resolve("mcp.json").writeText("""{"mcpServers":{}}""")
                    assertEquals(emptyList(), inspect(harness, agent).tools)
                } finally { harness.close() }
            }
        }

        test("offers what its plugins can set up") {
            with(it) {
                val files = AgentFiles(Path(home.path))
                val harness = harness(listOf(ExecPlugin(files, Sources.system()), McpPlugin(files, Sources.system()), ExecutorPlugin(Sources.system())))
                assertTrue(harness.integrations[Integration.Tools].orEmpty().containsAll(listOf("run_code", "memory", "computer")))
                assertFalse("run_code" in harness(emptyList()).integrations[Integration.Tools].orEmpty())
                assertEquals(setOf("host", "container", "ssh"), harness.integrations[Integration.Exec])
                assertEquals(setOf("http", "stdio"), harness.integrations[Integration.Mcp])
                assertEquals(emptySet(), harness.integrations[Integration.Secrets])
                val caps = ServerCapabilities("s", integrations = harness.integrations.mapKeys { it.key.name } + ("Future" to setOf("x")))
                assertTrue(caps.offers(Integration.Exec, "ssh") && !caps.offers(Integration.Secrets))
                assertTrue((null as ServerCapabilities?).offers(Integration.Secrets), "A Server that doesn't say allows everything")
            }
        }

        test("core tools a provider leaves out are reported unsupported") {
            with(it) {
                val narrow = object : TestModelProvider {
                    override val id = "test"
                    override suspend fun models() = listOf(ModelInfo("tools", tools = true))
                    override fun accepts(model: String, tool: ToolSpec) = tool.name != "memory"
                    override fun model(config: AgentConfig) = scriptedModel { _, _ -> flowOf(StreamFrame.End()) }
                }
                val harness = harness(providers = listOf(narrow))
                try {
                    val tools = inspect(harness, agent(harness, listOf("memory", "web_fetch"))).tools.associateBy { it.id }
                    assertFalse(tools.getValue("memory").state.actionable)
                    assertTrue(tools.getValue("web_fetch").state.actionable)
                } finally { harness.close() }
            }
        }

        test("many catalogued tools reach the model only through the catalog") {
            with(it) {
                val many = object : ServerPlugin {
                    override val definition = PluginDefinition("test.many", "Many")
                    override val catalogued = true
                    override suspend fun prepare(run: RunContext, activate: Boolean) = PluginTools((1..45).map { i ->
                        object : Tool {
                            override val descriptor = toolSpec("item_$i", "Item number $i")
                            override suspend fun execute(args: JsonObject) = "item $i"
                        }
                    })
                }
                val harness = harness(listOf(many))
                try {
                    val agent = agent(harness, listOf("memory"))
                    val session = harness.newSession(agent)
                    harness.composer.runner(agent, session.id).run(session.id, "hi").toList()
                    val sent = seen.last()
                    assertEquals(listOf("call_tool", "describe_tool", "find_tools", "memory"), sent.sorted())
                    assertEquals(49, inspect(harness, agent, session.id.value).tools.size)
                } finally { harness.close() }
            }
        }
    }
}
