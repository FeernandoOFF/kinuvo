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
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal const val MAX_HOOK_BYTES = 2 * 1024 * 1024
private const val MAX_HEADER_BYTES = 128
private const val HEADER_TIMEOUT_MILLIS = 10_000
private const val MAX_CONNECTIONS = 16
internal const val MAX_NONCE_BYTES = 64
internal const val MAX_PROOF_BYTES = 80

private fun hmac(token: String, vararg parts: ByteArray): String {
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(token.toByteArray(), "HmacSHA256")) }
    parts.forEach(mac::update)
    return mac.doFinal().joinToString("") { "%02x".format(it) }
}

/** Where the endpoint listens and the helper connects. Spelled out, as the JVM's own loopback is `::1` or `127.0.0.1` depending on options only one of them has. */
internal fun hookAddress(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

/** What the helper sends instead of the token: a MAC of the request under it, so a stand-in on a reused port never learns the token. */
internal fun requestProof(token: String, nonce: String, body: ByteArray): String = hmac(token, "request\n$nonce\n".toByteArray(), body)

/** What an endpoint that knows [token] answers with, so the helper can tell it reached the real endpoint and not a stand-in on a reused port. */
internal fun answerProof(token: String, nonce: String, status: String, body: ByteArray): String = hmac(token, "answer\n$nonce\n$status\n".toByteArray(), body)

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
 * The private, per-process loopback endpoint the hook helper talks to. A request is `nonce\n proof\n length\n bytes`, the answer `proof\n allow|block\n length\n bytes`; each proof is a MAC under the token, which is never sent.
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

    /** What the helper reads to find this endpoint. Created owner-only in one step; where that cannot be guaranteed this throws, so the turn is refused. */
    fun write(file: File) {
        val path = file.toPath()
        Files.deleteIfExists(path)
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } catch (e: UnsupportedOperationException) {
            throw IOException("The hook endpoint file cannot be made owner-only here", e)
        }
        if (Files.getPosixFilePermissions(path) != PosixFilePermissions.fromString("rw-------")) throw IOException("The hook endpoint file is not owner-only")
        Files.writeString(path, "$port\n$token\n")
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
        var nonce = ""
        val request = try {
            socket.soTimeout = HEADER_TIMEOUT_MILLIS
            nonce = input.readHeader(MAX_NONCE_BYTES) ?: return
            val received = input.readHeader(MAX_PROOF_BYTES) ?: return
            val length = input.readHeader(MAX_HEADER_BYTES)?.toIntOrNull()?.takeIf { it in 1..MAX_HOOK_BYTES } ?: return
            val payload = input.readNBytes(length)
            if (payload.size != length || !MessageDigest.isEqual(received.toByteArray(), requestProof(token, nonce, payload).toByteArray())) return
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
        val status = if (result.allowed) "allow" else "block"
        try {
            socket.getOutputStream().apply {
                write("${answerProof(token, nonce, status, body)}\n$status\n${body.size}\n".toByteArray())
                write(body)
                flush()
            }
        } catch (e: IOException) { /* the helper is gone; Codex blocks the call */ }
    }

    companion object {
        fun open(scope: CoroutineScope, io: CoroutineDispatcher, handler: suspend (String) -> CodexHookResult): CodexHookEndpoint {
            val token = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            val endpoint = CodexHookEndpoint(ServerSocket(0, MAX_CONNECTIONS, hookAddress()), token, scope, io, handler)
            scope.launch(io) { endpoint.accept() }
            return endpoint
        }
    }
}
