@file:RealTime

package kinuvo.harness.codex

import com.sun.net.httpserver.HttpServer
import kinuvo.testing.RealTime
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

internal const val STUB_REPLY = """{"jsonrpc":"2.0","id":1,"result":{"content":[],"isError":false}}"""

internal class SeenRequest(val method: String, val authorization: String?, val chosen: String?, val body: String)

/** A stand-in for the Server's MCP endpoint that records what reaches it; [stop] makes it unreachable. */
internal class StubMcp(private val onRequest: () -> Unit = {}) {
    val seen = CopyOnWriteArrayList<SeenRequest>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            onRequest()
            seen += SeenRequest(exchange.requestMethod, exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("X-Codex-Header"), exchange.requestBody.readBytes().decodeToString())
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, STUB_REPLY.length.toLong())
            exchange.responseBody.use { it.write(STUB_REPLY.toByteArray()) }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}/mcp"

    fun stop() = server.stop(0)
}
