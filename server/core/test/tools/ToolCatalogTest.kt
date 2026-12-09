package kinuvo.server.tools

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.rawSchemaSpec
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.session.ToolCallId
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolRun
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class ToolCatalogTestFixture {
    fun tool(name: String, description: String) = object : Tool {
        override val descriptor = rawSchemaSpec(name, description, buildJsonObject { put("type", JsonPrimitive("object")) })
        override suspend fun execute(args: JsonObject) = name
    }
    val catalogued = listOf(tool("linear__create_issue", "Create an issue"), tool("notion__search", "Search pages"))
    val tools = ToolCatalog.tools(catalogued).associateBy { it.descriptor.name }
    suspend fun call(name: String, vararg args: Pair<String, String>) =
        tools.getValue(name).execute(JsonObject(args.associate { it.first to JsonPrimitive(it.second) }))
}

val ToolCatalogTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ToolCatalogTestFixture() } asContextForEach {
        test("finds by words and describes schemas", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val found = call(ToolNames.FIND_TOOLS, "query" to "create issue")
                    assertTrue("linear__create_issue" in found && "notion__search" !in found)
                    assertTrue("notion__search" in call(ToolNames.FIND_TOOLS, "query" to ""))
                    assertTrue("\"parameters\":{\"type\":\"object\"}" in call(ToolNames.DESCRIBE_TOOL, "name" to "notion__search"))
                    assertFailsWith<IllegalArgumentException> { call(ToolNames.DESCRIBE_TOOL, "name" to "nope") }
                }
            }
        }

        test("calls go through the run", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val calls = mutableListOf<Pair<String, String>>()
                    val run = object : ToolRun {
                        override val tools = catalogued.map { it.descriptor }
                        override suspend fun call(name: String, args: String) =
                            kinuvo.protocol.session.SessionEntry.ToolResult(ToolCallId("c"), name, "done").also { calls += name to args }
                    }
                    val args = JsonObject(mapOf("name" to JsonPrimitive("notion__search"), "arguments" to JsonPrimitive("{\"q\":\"x\"}")))
                    assertEquals("done", tools.getValue(ToolNames.CALL_TOOL).execute(args, "id", run))
                    assertEquals(listOf("notion__search" to "{\"q\":\"x\"}"), calls)
                }
            }
        }
    }
}
