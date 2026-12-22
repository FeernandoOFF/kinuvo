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
import java.nio.file.attribute.PosixFilePermissions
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
    val heard = StringBuilder()
    var endpoint: CodexHookEndpoint? = null

    fun serve(handler: suspend (String) -> CodexHookResult) {
        endpoint = CodexHookEndpoint.open(scope, Dispatchers.IO) { raw -> synchronized(seen) { seen += raw }; handler(raw) }.also { it.write(endpointFile) }
    }

    fun start(input: ByteArray? = "{}".toByteArray(), cwd: File? = null, environment: Map<String, String> = emptyMap()): Process {
        val process = ProcessBuilder(defaultHelperCommand(File(dir, "helper")) + endpointFile.path).directory(cwd).apply { environment().putAll(environment) }.start()
        if (input != null) process.outputStream.use { it.write(input) } else process.outputStream.close()
        return process
    }

    fun run(input: ByteArray? = "{}".toByteArray(), cwd: File? = null, environment: Map<String, String> = emptyMap()): HelperRun {
        val process = start(input, cwd, environment)
        val out = process.inputStream
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val readers = listOf(thread { stdout.append(out.readBytes().decodeToString()) }, thread { stderr.append(process.errorStream.readBytes().decodeToString()) })
        check(process.waitFor(60, TimeUnit.SECONDS)) { "The helper did not exit" }
        readers.forEach { it.join() }
        return HelperRun(process.exitValue(), stdout.toString(), stderr.toString())
    }

    /**
     * A server that answers whoever connects with [reply], or nothing. With [proved] the reply `status\nlength\nbody` is prefixed by the proof an endpoint
     * holding [token] would give for that status and body, so only the reply's shape is under test.
     */
    fun raw(reply: ByteArray?, proved: Boolean = false, token: String = "token") {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        endpointFile.writeText("${server.localPort}\n$token\n")
        thread {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val nonce = input.readHeader(128).orEmpty()
                val proof = input.readHeader(128).orEmpty()
                val length = input.readHeader(128)?.toIntOrNull() ?: 0
                synchronized(heard) { heard.append("$nonce\n$proof\n$length\n").append(input.readNBytes(length).decodeToString()) }
                val answer = reply?.let { bytes ->
                    val text = bytes.decodeToString()
                    val parts = text.split("\n", limit = 3)
                    if (proved && parts.size == 3) "${answerProof(token, nonce, parts[0], parts[2].toByteArray())}\n".toByteArray() + bytes else bytes
                }
                answer?.let { socket.getOutputStream().apply { write(it); flush() } }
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

    test("a workspace's planted loader files, classes and the owner's JVM option variables have no effect on the helper") {
        helper { rig ->
            rig.serve { CodexHookResult(true, "{}") }
            val workspace = File(rig.dir, "workspace")
            File(workspace, "BOOT-INF/lib/codex-jvm.jar/kinuvo/harness/codex").mkdirs()
            File(workspace, "BOOT-INF/lib/codex-jvm.jar/kinuvo/harness/codex/CodexHookHelper.class").writeText("not a class")
            File(workspace, "kinuvo/harness/codex").mkdirs()
            File(workspace, "kinuvo/harness/codex/CodexHookHelper.class").writeText("not a class")
            File(workspace, "loader.properties").writeText("loader.main=planted.Main\n")
            val result = rig.run(cwd = workspace, environment = mapOf("JAVA_TOOL_OPTIONS" to "-javaagent:/nonexistent.jar", "JDK_JAVA_OPTIONS" to "-javaagent:/nonexistent.jar", "_JAVA_OPTIONS" to "-javaagent:/nonexistent.jar", "CLASSPATH" to workspace.path))
            assertEquals(0, result.exit, result.err)
            assertEquals("{}", result.out)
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
            for (reply in listOf("allow\n100\nabc", "allow\n", "allow\nx\n{}", "allow\n-1\n", "allow\n3000000\n", "maybe\n2\n{}", "allow\n0\n", "", "allow", null)) {
                rig.raw(reply?.toByteArray(), proved = true)
                rig.run().blocked()
            }
            rig.raw("block\n0\n".toByteArray(), proved = true)
            assertTrue("could not decide" in rig.run().err)
            rig.raw("allow\n2\n{}".toByteArray(), proved = true)
            assertEquals(0, rig.run().exit)
        }
    }

    test("an answer without the proof of the endpoint that holds the token is a block, even when it is well formed") {
        helper { rig ->
            rig.raw("allow\n2\n{}".toByteArray())
            rig.run().blocked()
            rig.raw("allow\n2\n{}".toByteArray(), proved = true, token = "another token")
            rig.endpointFile.writeText(rig.endpointFile.readText().replace("another token", "token"))
            rig.run().blocked()
        }
    }

    test("a stand-in on the endpoint's port never learns the token, only a MAC of the request") {
        helper { rig ->
            val token = "s3cr3t-token-value"
            rig.raw("allow\n2\n{}".toByteArray(), token = token)
            rig.run("""{"tool_name":"Bash"}""".toByteArray()).blocked()
            val request = synchronized(rig.heard) { rig.heard.toString() }
            assertTrue(request.isNotEmpty() && token !in request, request)
            assertTrue(request.lines()[1] == requestProof(token, request.lines()[0], """{"tool_name":"Bash"}""".toByteArray()))
        }
    }

    test("the endpoint file is created owner-only, replacing any file that was readable by others") {
        helper { rig ->
            Files.writeString(rig.endpointFile.toPath(), "old")
            Files.setPosixFilePermissions(rig.endpointFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
            rig.serve { CodexHookResult(true, "{}") }
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(rig.endpointFile.toPath()))
            assertEquals(2, rig.endpointFile.readLines().size)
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
