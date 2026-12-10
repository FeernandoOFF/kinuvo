package kinuvo.harness.acp

import kinuvo.harness.HarnessInstallResult
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

private const val OutputTail = 4096
private const val ReaderGraceMillis = 2_000L

/** Resolves [binary] the way [ProcessBuilder] does: along the PATH, trying the executable extensions on Windows. */
internal fun locateOnPath(binary: String, path: String? = System.getenv("PATH"), extensions: String? = System.getenv("PATHEXT")): String? {
    val names = if (currentPlatform == Platform.Windows) listOf(binary) + (extensions ?: ".COM;.EXE;.BAT;.CMD").split(';').filter { it.isNotBlank() }.map { binary + it } else listOf(binary)
    if (File(binary).isAbsolute) return names.map(::File).firstOrNull { it.isFile && it.canExecute() }?.path
    return path.orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
        .firstNotNullOfOrNull { dir -> names.map { File(dir, it) }.firstOrNull { it.isFile && it.canExecute() } }?.path
}

/**
 * Runs [argv] and keeps the tail of its output. On timeout or cancellation the process and its descendants are killed;
 * a reader still blocked after that is abandoned rather than awaited.
 */
internal suspend fun runInstall(argv: List<String>, timeoutMillis: Long): HarnessInstallResult {
    // Started without cancellation, so a cancel landing right after start() still reaches the cleanup below.
    val process = try { withContext(NonCancellable + Dispatchers.IO) { ProcessBuilder(argv).redirectErrorStream(true).start() } }
    catch (e: IOException) { return HarnessInstallResult(false, e.message ?: "Could not start the installer") }
    runCatching { process.outputStream.close() }
    val tail = StringBuilder()
    val reader = thread(isDaemon = true, name = "harness-install-output") {
        try {
            process.inputStream.bufferedReader().use { input ->
                val buffer = CharArray(1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    synchronized(tail) { tail.append(buffer, 0, n); if (tail.length > OutputTail) tail.delete(0, tail.length - OutputTail) }
                }
            }
        } catch (_: IOException) {}
    }
    var code: Int? = null
    try {
        currentCoroutineContext().ensureActive()
        code = withTimeoutOrNull(timeoutMillis) { runInterruptible(Dispatchers.IO) { process.waitFor() } }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) {
            if (process.isAlive) killTree(process)
            reader.join(ReaderGraceMillis)
            if (reader.isAlive) runCatching { process.inputStream.close() }
        }
    }
    val output = synchronized(tail) { tail.toString().trim() }
    return when (code) {
        null -> HarnessInstallResult(false, (output + "\nTimed out").trim())
        0 -> HarnessInstallResult(true, output)
        else -> HarnessInstallResult(false, output.ifBlank { "Exited with code $code" })
    }
}
