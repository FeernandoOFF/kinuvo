package kinuvo.harness.codex

import kinuvo.harness.McpServerDescriptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

private const val MAX_BODY_BYTES = 4 * 1024 * 1024
private const val MAX_LINE_BYTES = 8192
private const val MAX_HEADERS = 64
private const val MAX_PROXY_CONNECTIONS = 16
private const val REQUEST_TIMEOUT_MILLIS = 10_000
private const val CONNECT_TIMEOUT_MILLIS = 10_000
private const val COPY_BYTES = 8192

private val McpMethods = setOf("initialize", "notifications/initialized", "notifications/cancelled", "ping", "tools/list", "tools/call")
private val HttpMethods = setOf("GET", "POST", "DELETE")

/** The only request headers that reach Kinuvo's endpoint besides its own Authorization: the protocol's, never anything Codex adds. */
private val ForwardedRequest = listOf("Content-Type", "Accept", "Mcp-Session-Id", "Mcp-Protocol-Version", "Last-Event-ID")
private val ForwardedResponse = listOf("Content-Type", "Mcp-Session-Id")

private class ProxyRequest(val method: String, val target: String, val headers: Map<String, String>, val body: ByteArray?)

/**
 * A turn's private loopback endpoint for Kinuvo MCP. Codex is configured with its [url] and a random [capability] (the only credential Codex ever holds);
 * the proxy holds the descriptor's Authorization in memory and forwards to the descriptor's one fixed URL. A request is refused unless it carries the
 * capability, [permitted] says the turn is still the active run, and it is an MCP call whose `tools/call` names an allowed tool. It dies with its turn.
 */
internal class CodexMcpProxy private constructor(
    private val server: ServerSocket,
    val capability: String,
    private val upstream: URL,
    private val authorization: String,
    private val tools: Set<String>,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val permitted: () -> Boolean,
) {
    val url: String get() = "http://127.0.0.1:${server.localPort}$MCP_PATH"
    private val sockets = mutableSetOf<Socket>()
    private val upstreams = mutableSetOf<HttpURLConnection>()
    private val connections = AtomicInteger()
    @Volatile private var closed = false

    fun close() {
        closed = true
        runCatching { server.close() }
        synchronized(this) { (sockets.toList() to upstreams.toList()).also { sockets.clear(); upstreams.clear() } }.let { (open, forwarded) ->
            open.forEach { runCatching { it.close() } }
            forwarded.forEach { it.disconnect() }
        }
    }

    private fun accept() {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (e: IOException) { return }
            if (closed) {
                runCatching { socket.close() }
                return
            }
            if (connections.incrementAndGet() > MAX_PROXY_CONNECTIONS) {
                connections.decrementAndGet()
                runCatching { socket.close() }
                continue
            }
            synchronized(this) { sockets += socket }
            scope.launch(io) {
                try { serve(socket) } finally {
                    withContext(NonCancellable) {
                        synchronized(this@CodexMcpProxy) { sockets -= socket }
                        connections.decrementAndGet()
                        runCatching { socket.close() }
                    }
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        val out = socket.getOutputStream()
        try {
            socket.soTimeout = REQUEST_TIMEOUT_MILLIS
            val request = readRequest(socket.getInputStream())
            if (closed) return
            val rejected = when {
                request == null -> 400
                request.target.substringBefore('?') != MCP_PATH -> 404
                !MessageDigest.isEqual(request.headers["authorization"].orEmpty().toByteArray(), "Bearer $capability".toByteArray()) -> 401
                !permitted() -> 403
                request.method !in HttpMethods -> 405
                request.body != null && !allowed(request.body) -> 403
                else -> null
            }
            socket.soTimeout = 0
            if (rejected != null) reply(out, rejected) else forward(request!!, out)
        } catch (e: IOException) { /* the client is gone */ }
    }

    private fun readRequest(input: InputStream): ProxyRequest? {
        val (method, target) = input.readHeader(MAX_LINE_BYTES)?.trimEnd('\r')?.split(' ')?.takeIf { it.size == 3 } ?: return null
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readHeader(MAX_LINE_BYTES)?.trimEnd('\r') ?: return null
            if (line.isEmpty()) break
            if (headers.size >= MAX_HEADERS) return null
            val (name, value) = line.split(':', limit = 2).takeIf { it.size == 2 } ?: return null
            headers[name.trim().lowercase()] = value.trim()
        }
        if ("transfer-encoding" in headers) return null
        if (method != "POST") return ProxyRequest(method, target, headers, null)
        val length = headers["content-length"]?.toIntOrNull()?.takeIf { it in 1..MAX_BODY_BYTES } ?: return null
        return ProxyRequest(method, target, headers, input.readNBytes(length).takeIf { it.size == length } ?: return null)
    }

    private fun allowed(body: ByteArray): Boolean {
        val parsed = try { CodexJson.parseToJsonElement(body.decodeToString()) } catch (e: SerializationException) { return false }
        val messages = (parsed as? JsonArray) ?: listOf(parsed)
        return messages.isNotEmpty() && messages.all { message ->
            val call = message as? JsonObject ?: return false
            val method = call.text("method")
            method in McpMethods && (method != "tools/call" || (call["params"] as? JsonObject)?.text("name") in tools)
        }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun forward(request: ProxyRequest, out: OutputStream) {
        val connection = upstream.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        synchronized(this) { upstreams += connection }
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.requestMethod = request.method
            connection.setRequestProperty("Authorization", authorization)
            ForwardedRequest.forEach { name -> request.headers[name.lowercase()]?.let { connection.setRequestProperty(name, it) } }
            request.body?.let { body ->
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            out.write("HTTP/1.1 $status ${connection.responseMessage.orEmpty().filter { it >= ' ' }}\r\n".toByteArray())
            ForwardedResponse.forEach { name -> connection.getHeaderField(name)?.filter { it >= ' ' }?.let { out.write("$name: $it\r\n".toByteArray()) } }
            out.write("Connection: close\r\n\r\n".toByteArray())
            out.flush()
            val body = (if (status >= 400) connection.errorStream else connection.inputStream) ?: return
            body.use { stream ->
                val chunk = ByteArray(COPY_BYTES)
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    out.write(chunk, 0, read)
                    out.flush()
                }
            }
        } catch (e: IOException) {
            runCatching { reply(out, 502) }
        } finally {
            synchronized(this) { upstreams -= connection }
            connection.disconnect()
        }
    }

    private fun reply(out: OutputStream, status: Int) {
        out.write("HTTP/1.1 $status Refused\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    companion object {
        /** Listens on loopback for [scope]'s life; the descriptor's URL must be http or https. */
        fun open(scope: CoroutineScope, io: CoroutineDispatcher, descriptor: McpServerDescriptor, permitted: () -> Boolean): CodexMcpProxy {
            val upstream = URI(descriptor.url).toURL()
            require(upstream.protocol in setOf("http", "https")) { "The Kinuvo MCP endpoint is not an HTTP URL" }
            val capability = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            val server = ServerSocket(0, MAX_PROXY_CONNECTIONS, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            val proxy = CodexMcpProxy(server, capability, upstream, descriptor.authorization, descriptor.toolNames, scope, io, permitted)
            scope.launch(io) { proxy.accept() }
            return proxy
        }
    }
}
