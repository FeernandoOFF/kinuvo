import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private val nativeLibrary = Regex("""\.(so(\.\d+)*|dylib|dll|jnilib)$""")
private val signature = Regex("""META-INF/[^/]+\.(SF|RSA|DSA|EC)$""", RegexOption.IGNORE_CASE)

fun targetNative(path: String, os: String, arch: String): Boolean {
    val name = "/${path.lowercase()}"
    val foreignCpu = if (arch == "arm64") listOf("x86_64", "amd64", "x64") else listOf("aarch64", "arm64")
    if ((foreignCpu + listOf("i386", "/x86/", "ppc", "s390", "riscv", "loong", "mips")).any { it in name }) return false
    val systems = mapOf("macos" to listOf("macos", "darwin", "osx", ".dylib"),
        "linux" to listOf("linux"), "windows" to listOf("windows", "/win/", ".dll"))
    if (systems.any { (system, tokens) -> system != os && tokens.any { it in name } }) return false
    return listOf("freebsd", "aix/", "android", "/arm/").none { it in name }
}

fun ZipOutputStream.writeEntry(entry: ZipEntry, data: ByteArray) {
    val copy = ZipEntry(entry.name).apply {
        time = entry.time
        comment = entry.comment
        method = entry.method
        if (method == ZipEntry.STORED) {
            size = data.size.toLong()
            compressedSize = size
            crc = CRC32().apply { update(data) }.value
        }
    }
    putNextEntry(copy)
    write(data)
    closeEntry()
}

fun pruneNatives(data: ByteArray, os: String, arch: String): ByteArray {
    val entries = mutableListOf<Pair<ZipEntry, ByteArray>>()
    var removed = false
    ZipInputStream(ByteArrayInputStream(data)).use { source ->
        while (true) {
            val entry = source.nextEntry ?: break
            if (nativeLibrary.containsMatchIn(entry.name) && !targetNative(entry.name, os, arch)) removed = true
            else entries += ZipEntry(entry) to source.readBytes()
        }
    }
    if (!removed) return data
    return ByteArrayOutputStream().also { buffer ->
        ZipOutputStream(buffer).use { out ->
            entries.filterNot { signature.matches(it.first.name) }.forEach { (entry, bytes) -> out.writeEntry(entry, bytes) }
        }
    }.toByteArray()
}
