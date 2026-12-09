package kinuvo.server.tools

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.ToolSpec
import kinuvo.server.plugin.ParameterType
import kinuvo.server.plugin.ToolParameter
import kinuvo.server.plugin.rawSchemaSpec
import kinuvo.server.plugin.toolSpec
import kinuvo.server.TestHome
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kinuvo.harness.builtin.tools.RawSchemaToolDescriptor
import kinuvo.harness.builtin.tools.toDescriptor
import kinuvo.harness.builtin.tools.toSpec

private class ToolSpecsTestFixture {
    val home = TestHome()

    fun roundTrip(spec: ToolSpec) = spec.toDescriptor().toSpec()
}

val ToolSpecsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ToolSpecsTestFixture() } asContextForEach {
        test("typed specs survive the koog descriptor") {
            with(it) {
                val text = ToolParameter("text", "Text", ParameterType.String)
                val specs = listOf(
                    toolSpec("none", "No parameters"),
                    toolSpec("scalars", "Scalars", listOf(text, ToolParameter("n", "", ParameterType.Integer)),
                        listOf(ToolParameter("f", "Float", ParameterType.Float), ToolParameter("b", "Flag", ParameterType.Boolean),
                            ToolParameter("nothing", "Nothing", ParameterType.Null))),
                    toolSpec("nested", "Nested", listOf(
                        ToolParameter("mode", "Mode", ParameterType.Enum(arrayOf("a", "b"))),
                        ToolParameter("rows", "Rows", ParameterType.List(ParameterType.Object(listOf(text), listOf("text")))),
                        ToolParameter("free", "Free", ParameterType.Object(emptyList(), additionalProperties = true)),
                        ToolParameter("either", "Either", ParameterType.AnyOf(arrayOf(text, ToolParameter("count", "Count", ParameterType.Integer)))),
                    )),
                    AskUserTool().descriptor,
                    ShowHtmlTool().descriptor,
                    MemoryTool(home.agent, home.docs).descriptor,
                )
                for (spec in specs) assertEquals(spec, roundTrip(spec), spec.name)
            }
        }

        test("raw schemas are kept verbatim") {
            with(it) {
                val raw = rawSchemaSpec("mcp_search", "Search", buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") { putJsonObject("limit") { put("type", "integer"); put("maximum", 5) } }
                })
                assertEquals(raw, roundTrip(raw))
                assertEquals(raw.schema, assertIs<RawSchemaToolDescriptor>(raw.toDescriptor()).schema)
            }
        }
    }
}
