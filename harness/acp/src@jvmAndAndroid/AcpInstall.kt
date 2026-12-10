package kinuvo.harness.acp

import kinuvo.harness.HarnessInstallResult
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import kotlinx.coroutines.*
import java.io.File

private const val OutputTail = 4096

/** Resolves [binary] the way [ProcessBuilder] does: along the PATH, trying the executable extensions on Windows. */
internal fun locateOnPath(binary: String, path: String? = System.getenv("PATH"), extensions: String? = System.getenv("PATHEXT")): String? {
    val names = if (currentPlatform == Platform.Windows) listOf(binary) + (extensions ?: ".COM;.EXE;.BAT;.CMD").split(';').filter { it.isNotBlank() }.map { binary + it } else listOf(binary)
    if (File(binary).isAbsolute) return names.map(::File).firstOrNull { it.isFile && it.canExecute() }?.path
    return path.orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
        .firstNotNullOfOrNull { dir -> names.map { File(dir, it) }.firstOrNull { it.isFile && it.canExecute() } }?.path
}

internal suspend fun runInstall(argv: List<String>, timeoutMillis: Long): HarnessInstallResult = withContext(Dispatchers.IO) {
    val process = try { ProcessBuilder(argv).redirectErrorStream(true).start() }
    catch (e: java.io.IOException) { return@withContext HarnessInstallResult(false, e.message ?: "Could not start the installer") }
    process.outputStream.close()
    val tail = StringBuilder()
    val reader = launch {
        process.inputStream.bufferedReader().use { input ->
            val buffer = CharArray(1024)
            while (true) {
                val n = runInterruptible { input.read(buffer) }
                if (n < 0) break
                synchronized(tail) { tail.append(buffer, 0, n); if (tail.length > OutputTail) tail.delete(0, tail.length - OutputTail) }
            }
        }
    }
    val code = try { withTimeoutOrNull(timeoutMillis) { runInterruptible { process.waitFor() } } }
    finally { if (process.isAlive) process.destroyForcibly() }
    reader.join()
    val output = synchronized(tail) { tail.toString().trim() }
    when (code) {
        null -> HarnessInstallResult(false, (output + "\nTimed out").trim())
        0 -> HarnessInstallResult(true, output)
        else -> HarnessInstallResult(false, output.ifBlank { "Exited with code $code" })
    }
}
