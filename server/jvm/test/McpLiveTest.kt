package kinuvo.server.jvm

import kinuvo.testing.testNowSeconds
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import kinuvo.testing.onlyIfEnv
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.plugins.mcp.*

import kinuvo.protocol.session.AgentEvent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlinx.io.files.Path
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Needs network + npx; spawns the reference `server-everything` MCP server over stdio. */
private class McpLiveTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val config = """{"mcpServers": {"everything": {"command": "npx", "args": ["-y", "@modelcontextprotocol/server-everything"]}}}"""
}

val McpLiveTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { McpLiveTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("lists and calls stdio server tools", testConfig = TestConfig.onlyIfEnv("KINUVO_LIVE")) {
            with(it) {
                val file = Files.createTempFile("mcp", ".json").toFile().apply { writeText(config) }
                val manager = McpManager(listOf(Path(file.path)), testNowSeconds)
                runBlocking {
                    try {
                        val (tools, warnings) = manager.tools()
                        assertEquals(emptyList(), warnings)
                        val echo = tools.single { it.descriptor.name == "everything__echo" }
                        assertTrue("hello mcp" in echo.execute(buildJsonObject { put("message", "hello mcp") }))
                    } finally {
                        manager.close()
                    }
                }
            }
        }

        test("codex uses mcp tool", testConfig = TestConfig.onlyIfEnv("KINUVO_LIVE")) {
            with(it) {
                val home = temporaryDirectories.create("harness-live-mcp").toFile()
                File(home, "mcp.json").writeText(config.replace("\"args\"", "\"includeTools\": [\"echo\"], \"args\""))
                val harness = JvmAgentRuntime(Path(home.path))
                val agent = harness.store.agents().single().let { it.copy(config = it.config.copy(reasoning = "low")) }
                val session = harness.newSession(agent)
                runBlocking {
                    try {
                        val events = harness.composer.runner(agent).run(session.id, "Use the echo tool to echo 'pineapple-42', then tell me what it returned.").toList()
                        val calls = events.filterIsInstance<AgentEvent.ToolCallStart>()
                        assertTrue(calls.any { it.toolCallName == "everything__echo" }, "calls: $calls, events: $events")
                        assertTrue(events.filterIsInstance<AgentEvent.TextMessageEnd>().any { "pineapple-42" in it.text })
                    } finally {
                        harness.release(agent)
                    }
                }
            }
        }
    }
}
