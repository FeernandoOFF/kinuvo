@file:RealTime

package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.testing.RealTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class HelperRun(val exit: Int, val out: String, val err: String)

private class HelperRig {
    val dir: File = Files.createTempDirectory("codex-helper").toFile()
    val endpointFile = File(dir, "hook-endpoint")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val seen = mutableListOf<String>()
    var endpoint: CodexHookEndpoint? = null

    fun serve(handler: suspend (String) -> CodexHookResult) {
        endpoint = CodexHookEndpoint.open(scope, Dispatchers.IO) { raw -> synchronized(seen) { seen += raw }; handler(raw) }.also { it.write(endpointFile) }
    }

    fun start(input: ByteArray? = "{}".toByteArray()): Process {
        val process = ProcessBuilder(defaultHelperCommand() + endpointFile.path).start()
        if (input != null) process.outputStream.use { it.write(input) } else process.outputStream.close()
        return process
    }

    fun run(input: ByteArray? = "{}".toByteArray()): HelperRun {
        val process = start(input)
        val out = process.inputStream
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val readers = listOf(thread { stdout.append(out.readBytes().decodeToString()) }, thread { stderr.append(process.errorStream.readBytes().decodeToString()) })
        check(process.waitFor(60, TimeUnit.SECONDS)) { "The helper did not exit" }
        readers.forEach { it.join() }
        return HelperRun(process.exitValue(), stdout.toString(), stderr.toString())
    }

    /** A server that answers with raw [reply] bytes, or nothing, to whoever connects. */
    fun raw(reply: ByteArray?) {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        endpointFile.writeText("${server.localPort}\ntoken\n")
        thread {
            server.accept().use { socket ->
                socket.getInputStream().readNBytes(1)
                reply?.let { socket.getOutputStream().apply { write(it); flush() } }
            }
            server.close()
        }
    }

    fun close() {
        endpoint?.close()
        scope.cancel()
        dir.deleteRecursively()
    }
}

private suspend fun helper(block: suspend (HelperRig) -> Unit) {
    val rig = HelperRig()
    try { withTimeout(120_000) { block(rig) } } finally { rig.close() }
}

private fun HelperRun.blocked() = assertTrue(exit == 2 && out.isEmpty() && err.isNotBlank(), "exit=$exit out=$out err=$err")

val CodexHookHelperTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("an allow answer is copied to stdout with exit 0, and the hook input reaches the gate untouched") {
        helper { rig ->
            rig.serve { CodexHookResult(true, """{"hookSpecificOutput":{"permissionDecision":"allow"}}""") }
            val input = """{"tool_name":"Bash","transcript_path":"/never/read","tool_input":{"command":"ls"}}"""
            val result = rig.run(input.toByteArray())
            assertEquals(0, result.exit, result.err)
            assertEquals("""{"hookSpecificOutput":{"permissionDecision":"allow"}}""", result.out)
            assertEquals(listOf(input), rig.seen)
        }
    }

    test("a block answer exits 2 with its reason on stderr and nothing on stdout") {
        helper { rig ->
            rig.serve { CodexHookResult(false, "Blocked by the Deny rule `ls`.") }
            val result = rig.run()
            assertEquals(2, result.exit)
            assertEquals("Blocked by the Deny rule `ls`.", result.err.trim())
            assertEquals("", result.out)
        }
    }

    test("every failure of the helper's own is a block: no endpoint, a bad endpoint file, a closed endpoint, no input and too much input") {
        helper { rig ->
            rig.run().blocked()
            rig.endpointFile.writeText("garbage")
            rig.run().blocked()
            rig.endpointFile.writeText("1\nx\n")
            rig.run().blocked()
            rig.serve { CodexHookResult(true, "{}") }
            rig.run(input = ByteArray(0)).blocked()
            rig.run(input = ByteArray(MAX_HOOK_BYTES + 1) { 'a'.code.toByte() }).blocked()
            rig.endpoint!!.close()
            rig.run().blocked()
        }
    }

    test("a truncated, malformed, unknown or disconnected answer is a block, never an allow") {
        helper { rig ->
            for (reply in listOf("allow\n100\nabc", "allow\n", "allow\nx\n{}", "allow\n-1\n", "allow\n3000000\n", "maybe\n2\n{}", "", "allow", null)) {
                rig.raw(reply?.toByteArray())
                rig.run().blocked()
            }
            rig.raw("block\n0\n".toByteArray())
            assertTrue("could not decide" in rig.run().err)
        }
    }

    test("a request with the wrong token gets no answer, so the call is blocked and never reaches the gate") {
        helper { rig ->
            rig.serve { CodexHookResult(true, "{}") }
            rig.endpointFile.writeText("${rig.endpoint!!.port}\nwrong\n")
            rig.run().blocked()
            assertTrue(rig.seen.isEmpty())
        }
    }

    test("a helper that is killed or times out disconnects, which cancels the gate's call") {
        helper { rig ->
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            rig.serve {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            val process = rig.start()
            started.await()
            process.destroyForcibly().waitFor()
            cancelled.await()
        }
    }
}
