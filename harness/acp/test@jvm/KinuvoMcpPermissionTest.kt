package kinuvo.harness.acp

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.McpServerDescriptor
import kotlinx.serialization.json.*
import kotlin.test.*

val KinuvoMcpPermissionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("only an offered kinuvo tool is recognised") {
        val offered = McpServerDescriptor("http://127.0.0.1/mcp", "Bearer test", setOf("deploy"))
        fun request(server: String, name: String) = buildJsonObject {
            putJsonObject("subject") { putJsonObject("toolCall") {
                putJsonObject("rawInput") { put("serverName", server); put("toolName", name) }
            } }
        }
        assertTrue(recognisesKinuvoCall(request("kinuvo", "deploy"), offered))
        assertFalse(recognisesKinuvoCall(request("private", "deploy"), offered))
        assertFalse(recognisesKinuvoCall(request("kinuvo", "private"), offered))
        assertFalse(recognisesKinuvoCall(request("kinuvo", "deploy"), null))
        assertFalse(recognisesKinuvoCall(buildJsonObject { put("title", "kinuvo deploy") }, offered))
        fun titled(title: String) = buildJsonObject { putJsonObject("toolCall") { put("title", title); putJsonObject("rawInput") { put("text", "x") } } }
        assertTrue(recognisesKinuvoCall(titled("mcp__kinuvo__deploy"), offered))
        assertFalse(recognisesKinuvoCall(titled("mcp__other__deploy"), offered))
        assertFalse(recognisesKinuvoCall(titled("deploy"), offered))
        assertFalse(recognisesKinuvoCall(buildJsonObject { putJsonObject("toolCall") { put("title", "mcp__kinuvo__deploy"); putJsonObject("rawInput") { put("server", "private") } } }, offered))
        assertTrue(recognisesKinuvoCall(buildJsonObject { putJsonObject("toolCall") { putJsonObject("rawInput") { put("server", "kinuvo"); put("tool", "deploy") } } }, offered))
        assertFalse(offered.toString().contains("Bearer"))
    }
}
