package kinuvo.harness.codex

import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.system.exitProcess

private const val CONNECT_TIMEOUT_MILLIS = 5_000
private const val UNDECIDED = "Kinuvo could not decide this tool call"

/**
 * The command Codex runs for every tool call: it copies the hook's stdin to the Session's gate over the private endpoint named by its one argument,
 * and copies the gate's answer back. It parses nothing and reads no transcript. It exits 0 with the gate's output only for a complete, well-formed
 * `allow` answer whose proof shows it came from the endpoint that holds the token and whose body is not empty; every other outcome (no endpoint, refused connection, truncated or unknown answer, any exception) exits 2 with a reason, which
 * blocks the call. A crash or kill is a failed hook, which the generated config blocks too.
 */
object CodexHookHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        val code = try { run(args) } catch (t: Throwable) { block(UNDECIDED) }
        System.out.flush()
        exitProcess(code)
    }

    private fun block(reason: String): Int {
        System.err.println(reason)
        System.err.flush()
        return 2
    }

    private fun run(args: Array<String>): Int {
        val (port, token) = File(args.singleOrNull() ?: return block(UNDECIDED)).readLines().let { it[0].trim().toInt() to it[1].trim() }
        val input = System.`in`.readNBytes(MAX_HOOK_BYTES + 1)
        if (input.isEmpty() || input.size > MAX_HOOK_BYTES) return block(UNDECIDED)
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_TIMEOUT_MILLIS)
            socket.getOutputStream().apply {
                write("$nonce\n${requestProof(token, nonce, input)}\n${input.size}\n".toByteArray())
                write(input)
                flush()
            }
            val stream = socket.getInputStream()
            val proof = stream.readHeader(MAX_PROOF_BYTES)
            val status = stream.readHeader(16)
            val length = stream.readHeader(16)?.toIntOrNull()?.takeIf { it in 0..MAX_HOOK_BYTES } ?: return block(UNDECIDED)
            val body = stream.readNBytes(length)
            if (body.size != length || status == null || proof == null) return block(UNDECIDED)
            if (!MessageDigest.isEqual(proof.toByteArray(), answerProof(token, nonce, status, body).toByteArray())) return block(UNDECIDED)
            return when (status) {
                "allow" -> if (body.isEmpty()) block(UNDECIDED) else { System.out.write(body); 0 }
                "block" -> block(body.decodeToString().ifBlank { UNDECIDED })
                else -> block(UNDECIDED)
            }
        }
    }
}
