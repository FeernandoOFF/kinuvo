package kinuvo.harness.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

fun interface CodexLauncher {
    suspend fun start(command: List<String>, cwd: String?, environment: Map<String, String>): Process
}

/** Starts the argv as a local process, blocking on [io]; a caller cancelled meanwhile gets the started process killed, not dropped. */
fun processLauncher(io: CoroutineDispatcher) = CodexLauncher { command, cwd, environment ->
    val started = AtomicReference<Process?>()
    try {
        withContext(io) {
            ProcessBuilder(command).directory(cwd?.let(::File)).apply { environment().putAll(environment) }.start().also(started::set)
        }
    } catch (e: CancellationException) {
        started.get()?.let(::killTree)
        throw e
    }
}

const val DEFAULT_MAX_LINE_BYTES = 8 * 1024 * 1024
const val DEFAULT_STDERR_TAIL_BYTES = 8 * 1024
private const val STDERR_DRAIN_MILLIS = 1_000L
private const val READ_CHUNK_BYTES = 8192

/** A `codex app-server` process speaking newline-delimited JSON-RPC; the argv runs without a shell. */
class CodexProcess private constructor(
    private val process: Process,
    private val io: CoroutineDispatcher,
    maxLineBytes: Int,
    private val stderrLimit: Int,
) : CodexChannel {
    private val input = process.inputStream
    private val output = process.outputStream
    private val framer = JsonlFramer(maxLineBytes)
    private val chunk = ByteArray(READ_CHUNK_BYTES)
    private var tail = ByteArray(0)
    private var truncated = false

    private lateinit var drain: Job

    override suspend fun stderrTail(): String {
        withTimeoutOrNull(STDERR_DRAIN_MILLIS) { drain.join() }
        return redactSecrets(currentTail())
    }

    /** A tail cut mid-token starts at its first whitespace, so no half of a secret is left unrecognizable. */
    @Synchronized
    private fun currentTail() = tail.decodeToString().let { text -> if (truncated) text.dropWhile { !it.isWhitespace() } else text }

    val exitCode: Int? get() = if (process.isAlive) null else process.exitValue()

    override suspend fun readLine(): String? = withContext(io) { readBounded() }

    private fun readBounded(): String? {
        while (true) {
            framer.poll()?.let { return it }
            val count = input.read(chunk)
            if (count < 0) return null
            framer.feed(chunk, 0, count)
        }
    }

    override suspend fun writeLine(line: String) = withContext(io) {
        output.write(line.toByteArray(Charsets.UTF_8))
        output.write('\n'.code)
        output.flush()
    }

    suspend fun awaitExit(): Int = withContext(io) { process.waitFor() }

    override fun close() = killTree(process)

    @Synchronized
    private fun appendStderr(buffer: ByteArray, count: Int) {
        val merged = tail + buffer.copyOf(count)
        if (merged.size > stderrLimit) truncated = true
        tail = if (merged.size > stderrLimit) merged.copyOfRange(merged.size - stderrLimit, merged.size) else merged
    }

    private fun drainStderr() {
        val buffer = ByteArray(4096)
        val error = process.errorStream
        while (true) {
            val count = try { error.read(buffer) } catch (_: IOException) { -1 }
            if (count < 0) return
            appendStderr(buffer, count)
        }
    }

    companion object {
        suspend fun start(
            command: List<String>,
            scope: CoroutineScope,
            io: CoroutineDispatcher,
            cwd: String? = null,
            environment: Map<String, String> = emptyMap(),
            launcher: CodexLauncher = processLauncher(io),
            maxLineBytes: Int = DEFAULT_MAX_LINE_BYTES,
            stderrTailBytes: Int = DEFAULT_STDERR_TAIL_BYTES,
        ): CodexProcess {
            val process = CodexProcess(launcher.start(command, cwd, environment), io, maxLineBytes, stderrTailBytes)
            process.drain = scope.launch(io) { process.drainStderr() }
            return process
        }
    }
}
