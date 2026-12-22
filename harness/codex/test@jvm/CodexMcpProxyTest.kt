@file:RealTime

package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.McpServerDescriptor
import kinuvo.testing.RealTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val AUTHORIZATION = "Bearer server-secret"
private fun call(tool: String) = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":{}}}"""

private class ProxyRig(permitted: () -> Boolean = { true }, upstream: Boolean = true) {
    private val stub = StubMcp().also { if (!upstream) it.stop() }
    val seen get() = stub.seen
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val proxy = CodexMcpProxy.open(scope, Dispatchers.IO, McpServerDescriptor(stub.url, AUTHORIZATION, setOf("probe", "other")), permitted)

    fun post(body: String, capability: String? = proxy.capability, path: String = MCP_PATH, method: String = "POST"): Pair<Int, String> {
        val connection = URI(proxy.url.replace(MCP_PATH, path)).toURL().openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.setRequestProperty("X-Codex-Header", "chosen")
            capability?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            code to (if (code >= 400) connection.errorStream else connection.inputStream)?.readBytes()?.decodeToString().orEmpty()
        } finally {
            connection.disconnect()
        }
    }

    fun close() {
        proxy.close()
        scope.cancel()
        stub.stop()
    }
}

private suspend fun withRig(rig: ProxyRig = ProxyRig(), block: suspend (ProxyRig) -> Unit) = try { block(rig) } finally { rig.close() }

val CodexMcpProxyTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("an allowed call is forwarded to the fixed URL with the Server's authorization and none of Codex's own headers") {
        withRig { rig ->
            assertEquals(200 to STUB_REPLY, rig.post(call("probe")))
            val seen = rig.seen.single()
            assertEquals(AUTHORIZATION, seen.authorization)
            assertEquals(null, seen.chosen)
            assertTrue(rig.capability() !in seen.body)
            assertEquals(200, rig.post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""").first)
        }
    }

    test("a request without the capability, for another path, tool or method, or malformed never reaches the Server") {
        withRig { rig ->
            assertEquals(401, rig.post(call("probe"), capability = null).first)
            assertEquals(401, rig.post(call("probe"), capability = "stale").first)
            assertEquals(404, rig.post(call("probe"), path = "/other").first)
            assertEquals(403, rig.post(call("secret")).first)
            assertEquals(403, rig.post("[${call("probe")},${call("secret")}]").first)
            assertEquals(403, rig.post("""{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"file:///etc/passwd"}}""").first)
            assertEquals(403, rig.post("""{"jsonrpc":"2.0","id":1,"result":{}}""").first)
            assertEquals(403, rig.post("not json").first)
            assertEquals(405, rig.post("", method = "PUT").first)
            assertTrue(rig.seen.isEmpty())
        }
    }

    test("a request outside the active run is refused, and a closed proxy's capability fails") {
        var active = true
        withRig(ProxyRig(permitted = { active })) { rig ->
            assertEquals(200, rig.post(call("probe")).first)
            active = false
            assertEquals(403, rig.post(call("probe")).first)
            assertEquals(1, rig.seen.size)
            rig.proxy.close()
            assertFailsWith<IOException> { rig.post(call("probe")) }
        }
    }

    test("an unreachable Server is a gateway error, never a result") {
        withRig(ProxyRig(upstream = false)) { rig -> assertEquals(502, rig.post(call("probe")).first) }
    }

    test("a descriptor that is not an HTTP URL is refused") {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            assertFailsWith<IllegalArgumentException> { CodexMcpProxy.open(scope, Dispatchers.IO, McpServerDescriptor("file:///etc/passwd", AUTHORIZATION, setOf("probe"))) { true } }
        } finally {
            scope.cancel()
        }
    }
}

private fun ProxyRig.capability() = proxy.capability
