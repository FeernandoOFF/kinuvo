package kinuvo.plugins.mcp

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.plugin.PluginStorage

import kotlinx.serialization.json.*
import kotlinx.io.files.Path
import java.io.File
import kinuvo.server.plugin.SecretResolver
import kinuvo.server.plugin.modelAlias
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotEquals
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.ConfigScope
import kinuvo.protocol.mcp.McpCatalog
import kinuvo.protocol.mcp.SaveMcpParams
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertFailsWith

private class McpConfigTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val dir = temporaryDirectories.create("mcp").toFile()
    fun file(name: String, text: String) = File(dir, name).apply { writeText(text) }.let { Path(it.path) }
}

val McpConfigTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { McpConfigTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("parses claude code format with env expansion and overrides") {
            with(it) {
                val shared = file("shared.json", """
                    {"mcpServers": {
                      "fs": {"command": "npx", "args": ["-y", "server-fs", "${'$'}{HOME_DIR}"], "env": {"TOKEN": "${'$'}{TOKEN:-none}"}},
                      "api": {"type": "http", "url": "https://x/mcp", "headers": {"Authorization": "Bearer ${'$'}{API_KEY}"}},
                      "old": {"type": "sse", "url": "https://x/sse"},
                      "broken": {"type": "http", "url": "${'$'}{MISSING}"}
                    }}""")
                val agent = file("agent.json", """{"mcpServers": {"fs": {"command": "fs-local", "excludeTools": ["delete"]}}}""")

                val (servers, errors) = McpConfig.load(listOf(shared, agent, Path(dir.path, "absent.json"))) { _, v -> SecretResolver.None.expand(v, mapOf("HOME_DIR" to "/h", "API_KEY" to "k"), "test") }

                val byName = servers.associateBy { it.name }
                assertEquals(McpServerConfig.Stdio("fs", "fs-local", excludeTools = listOf("delete")), byName["fs"])
                assertEquals(McpServerConfig.Http("api", "https://x/mcp", mapOf("Authorization" to "Bearer k")), byName["api"])
                assertEquals(setOf("fs", "api"), byName.keys)
                assertTrue(errors.any { "old" in it && "unsupported type 'sse'" in it }, "$errors")
                assertTrue(errors.any { "broken" in it && "MISSING" in it }, "$errors")
                assertTrue(!byName.getValue("fs").allows("delete") && byName.getValue("fs").allows("read"))
            }
        }

        test("env defaults and stdio inference") {
            with(it) {
                val cfg = McpConfig.parse("s", Json.parseToJsonElement("""{"command":"run","env":{"A":"${'$'}{A:-dflt}"}}""").jsonObject) { SecretResolver.None.expand(it, emptyMap(), "test") }
                assertEquals(McpServerConfig.Stdio("s", "run", env = mapOf("A" to "dflt")), cfg)
            }
        }

        test("secrets stay out of arguments") {
            with(it) {
                val error = runCatching { McpConfig.parse("s", Json.parseToJsonElement("""{"command":"run","args":["--token=${'$'}{pass://K/GitHub/token}"]}""").jsonObject) }
                assertTrue("put them in env" in error.exceptionOrNull()!!.message!!)
            }
        }

        test("aliases are scoped and do not collide after sanitizing or truncation") {
            with(it) {
                fun alias(server: String, tool: String) = McpTool.identity(McpServerConfig.Stdio(server, "run"), tool).modelAlias()
                assertNotEquals(alias("my.server", "tool"), alias("my_server", "tool"))
                assertNotEquals(alias("a__b", "c"), alias("a", "b__c"))
                val long = "tool".repeat(30)
                assertNotEquals(alias("server", long + "a"), alias("server", long + "b"))
                assertTrue(alias("server", long).matches(Regex("[A-Za-z0-9_-]{1,64}")))
            }
        }

        test("identities distinguish shared and agent scoped servers") {
            with(it) {
                val json = Json.parseToJsonElement("""{"command":"run"}""").jsonObject
                val shared = McpConfig.parse("server", json, "shared")
                val agent = McpConfig.parse("server", json, "agents/kai")
                assertNotEquals(McpTool.identity(shared, "tool"), McpTool.identity(agent, "tool"))
                assertEquals("shared/server", shared.instanceId)
                assertEquals("agents/kai/server", agent.instanceId)
            }
        }

        test("approval override is parsed and validated") {
            with(it) {
                val cfg = McpConfig.parse("s", Json.parseToJsonElement("""{"command":"run","approval":"auto"}""").jsonObject)
                assertEquals("auto", cfg.approval)
                val (_, errors) = McpConfig.load(listOf(file("bad.json", """{"mcpServers":{"b":{"command":"x","approval":"maybe"}}}""")))
                assertTrue(errors.single().contains("approval must be auto or ask"))
            }
        }

        test("shared servers can be limited to some agents") {
            with(it) {
                val shared = file("shared.json", """{"mcpServers":{"work":{"url":"https://w/mcp","agents":["main"]},"all":{"url":"https://a/mcp"}}}""")
                assertEquals(listOf("work", "all"), McpConfig.load(listOf(shared), agentId = AgentId("main")).first.map { it.name })
                assertEquals(listOf("all"), McpConfig.load(listOf(shared), agentId = AgentId("other")).first.map { it.name })
                assertEquals(listOf(AgentId("main")), McpConfig.load(listOf(shared)).first.first().agents)
            }
        }

        test("create only preserves restrictions and serializes duplicate adds") {
            with(it) {
                val files = TestStorage(Path(dir.path))
                val management = McpPlugin(files, Sources.system()).mcp
                val id = AgentId("main")
                val preset = McpCatalog.first { it.id == "todoist" }.server()
                val restricted = preset.copy(includeTools = listOf("read"), excludeTools = listOf("delete"))
                management.saveMcp(SaveMcpParams(id, restricted))
                val before = File(files.mcp(id).toString()).readText()
                assertFailsWith<IllegalArgumentException> { management.saveMcp(SaveMcpParams(id, preset), createOnly = true) }
                assertEquals(before, File(files.mcp(id).toString()).readText())
                assertFailsWith<IllegalArgumentException> { management.saveMcp(SaveMcpParams(id, preset.copy(name = "alias")), createOnly = true) }
                val shared = McpCatalog.first { it.id == "linear" }.server(ConfigScope.Shared)
                management.saveMcp(SaveMcpParams(id, shared))
                assertFailsWith<IllegalArgumentException> { management.saveMcp(SaveMcpParams(id, shared.copy(scope = ConfigScope.Agent)), createOnly = true) }
                val new = McpCatalog.first { it.id == "notion" }.server()
                val results = coroutineScope {
                    List(2) { async { runCatching { management.saveMcp(SaveMcpParams(id, new), createOnly = true) } } }.awaitAll()
                }
                assertEquals(1, results.count { it.isSuccess })
                assertEquals(1, management.mcpServers(Agent(id, "Main", AgentConfig())).count { it.name == new.name })
            }
        }

        test("removing an agent drops it from shared servers") {
            with(it) {
                val files = TestStorage(Path(dir.path))
                val shared = McpFiles(files.sharedMcp, kinuvo.protocol.agent.ConfigScope.Shared)
                shared.save(kinuvo.protocol.mcp.McpServerInfo("work", kinuvo.protocol.agent.ConfigScope.Shared, url = "https://w/mcp", agents = listOf(AgentId("main"), AgentId("old"))))
                McpPlugin(files, Sources.system()).mcp.removeAgent(AgentId("old"))
                assertEquals(listOf(AgentId("main")), shared.get("work")?.agents)
            }
        }
    }
}

private class TestStorage(override val home: Path) : PluginStorage {
    override val sharedMcp = Path(home, "mcp.json")
    override fun mcp(id: AgentId) = Path(home, "agents", id.value, "mcp.json")
    override fun agentExists(id: AgentId) = true
    override fun loadEnv(agentId: AgentId?, process: Map<String, String>) = process
    override fun knowledgeOptions() = emptyMap<String, String>()
}
