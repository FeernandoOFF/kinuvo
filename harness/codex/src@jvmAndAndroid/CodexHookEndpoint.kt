package kinuvo.harness.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

internal const val MAX_HOOK_BYTES = 2 * 1024 * 1024
private const val MAX_HEADER_BYTES = 128
private const val HEADER_TIMEOUT_MILLIS = 10_000
private const val MAX_CONNECTIONS = 16

/** Reads one `\n`-terminated header line of at most [max] bytes; null at end of input or when the line is longer. */
internal fun InputStream.readHeader(max: Int): String? {
    val out = ByteArrayOutputStream()
    while (true) {
        val next = read()
        if (next < 0 || out.size() >= max) return null
        if (next == '\n'.code) return out.toString(Charsets.UTF_8)
        out.write(next)
    }
}

/**
 * The private, per-process loopback endpoint the hook helper talks to. A request is `token\n length\n bytes`, the answer `allow|block\n length\n bytes`.
 * A request with the wrong token, a malformed header, or one that exceeds the limits gets no answer, which the helper turns into a block. The handler
 * is cancelled when the helper disconnects, so a call whose hook timed out or crashed settles instead of waiting on an owner who can no longer be heard.
 */
internal class CodexHookEndpoint private constructor(
    private val server: ServerSocket,
    private val token: String,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val handler: suspend (String) -> CodexHookResult,
) {
    val port: Int get() = server.localPort
    private val open = mutableSetOf<Socket>()
    private val connections = AtomicInteger()

    /** What the helper reads to find this endpoint; owner-only. */
    fun write(file: File) {
        file.writeText("$port\n$token\n")
        runCatching { file.setReadable(false, false); file.setReadable(true, true); file.setWritable(false, false); file.setWritable(true, true) }
    }

    fun close() {
        runCatching { server.close() }
        synchronized(open) { open.toList().also { open.clear() } }.forEach { runCatching { it.close() } }
    }

    private fun accept() {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (e: IOException) { return }
            if (connections.incrementAndGet() > MAX_CONNECTIONS) {
                connections.decrementAndGet()
                runCatching { socket.close() }
                continue
            }
            synchronized(open) { open += socket }
            scope.launch(io) {
                try { serve(socket) } finally {
                    withContext(NonCancellable) {
                        synchronized(open) { open -= socket }
                        connections.decrementAndGet()
                        runCatching { socket.close() }
                    }
                }
            }
        }
    }

    private suspend fun serve(socket: Socket) {
        val input = socket.getInputStream()
        val request = try {
            socket.soTimeout = HEADER_TIMEOUT_MILLIS
            val received = input.readHeader(MAX_HEADER_BYTES) ?: return
            val length = input.readHeader(MAX_HEADER_BYTES)?.toIntOrNull()?.takeIf { it in 1..MAX_HOOK_BYTES } ?: return
            val payload = input.readNBytes(length)
            if (payload.size != length || !MessageDigest.isEqual(received.toByteArray(), token.toByteArray())) return
            socket.soTimeout = 0
            payload.decodeToString()
        } catch (e: IOException) {
            return
        }
        val handling = scope.async(io) { handler(request) }
        val watching = scope.launch(io) {
            try { input.read() } catch (e: IOException) { /* closed */ }
            handling.cancel()
        }
        val result = try {
            handling.await()
        } catch (e: CancellationException) {
            if (!scope.isActive) throw e
            return
        } catch (e: Exception) {
            CodexHookResult(false, "Kinuvo could not decide this tool call")
        } finally {
            watching.cancel()
        }
        val body = result.body.toByteArray(Charsets.UTF_8)
        try {
            socket.getOutputStream().apply {
                write("${if (result.allowed) "allow" else "block"}\n${body.size}\n".toByteArray())
                write(body)
                flush()
            }
        } catch (e: IOException) { /* the helper is gone; Codex blocks the call */ }
    }

    companion object {
        fun open(scope: CoroutineScope, io: CoroutineDispatcher, handler: suspend (String) -> CodexHookResult): CodexHookEndpoint {
            val token = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            val endpoint = CodexHookEndpoint(ServerSocket(0, MAX_CONNECTIONS, InetAddress.getLoopbackAddress()), token, scope, io, handler)
            scope.launch(io) { endpoint.accept() }
            return endpoint
        }
    }
}
