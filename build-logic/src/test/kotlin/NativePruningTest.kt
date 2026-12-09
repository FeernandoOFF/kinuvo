import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativePruningTest {
    private fun jar(vararg names: String) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            names.forEach { out.writeEntry(ZipEntry(it).apply { method = ZipEntry.DEFLATED }, "payload".toByteArray()) }
        }
    }.toByteArray()

    private fun names(bytes: ByteArray) = ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        buildSet { while (true) add((zip.nextEntry ?: break).name) }
    }

    @Test fun platformMatrix() {
        val paths = mapOf(
            ("macos" to "arm64") to "darwin/aarch64/libzstd.dylib",
            ("macos" to "x64") to "darwin/x86_64/libzstd.dylib",
            ("linux" to "arm64") to "linux/aarch64/libzstd.so",
            ("linux" to "x64") to "linux/amd64/libzstd.so",
            ("windows" to "arm64") to "win/aarch64/libzstd.dll",
            ("windows" to "x64") to "win/amd64/libzstd.dll")
        for ((target, keep) in paths) for (path in paths.values) {
            assertEquals(path == keep, targetNative(path, target.first, target.second), "$target $path")
        }
    }

    @Test fun modifiedJarKeepsClassesAndLicensesButDropsSignatures() {
        val original = jar("Example.class", "META-INF/LICENSE", "META-INF/UPSTREAM.SF",
            "darwin/aarch64/engine.so", "linux-x86_64/engine.so")
        assertEquals(setOf("Example.class", "META-INF/LICENSE", "darwin/aarch64/engine.so"),
            names(pruneNatives(original, "macos", "arm64")))
        val unchanged = jar("Example.class", "META-INF/UPSTREAM.SF")
        assertContentEquals(unchanged, pruneNatives(unchanged, "linux", "x64"))
    }

    @Test fun webrtcClassifiers() {
        val paths = mapOf(("macos" to "arm64") to "libwebrtc-java-macos-aarch64.dylib",
            ("macos" to "x64") to "libwebrtc-java-macos-x86_64.dylib",
            ("linux" to "x64") to "libwebrtc-java-linux-x86_64.so",
            ("windows" to "x64") to "webrtc-java-windows-x86_64.dll")
        for (target in paths.keys + ("linux" to "arm64")) for ((platform, path) in paths) {
            val result = names(pruneNatives(jar(path, "META-INF/licenses/webrtc/LICENSE.md"), target.first, target.second))
            assertEquals(platform == target, path in result)
            assertTrue("META-INF/licenses/webrtc/LICENSE.md" in result)
        }
    }

    @Test fun storedEntriesHaveUpdatedSizeAndCrc() {
        val bytes = ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { it.writeEntry(ZipEntry("nested.jar").apply { method = ZipEntry.STORED }, jar("Example.class")) }
        }.toByteArray()
        ZipInputStream(ByteArrayInputStream(bytes)).use {
            assertEquals(ZipEntry.STORED, it.nextEntry.method)
            assertTrue(it.readBytes().isNotEmpty())
        }
    }

    @Test fun executableJarPrunesOuterAndNestedNatives() {
        val directory = Files.createTempDirectory("native-pruning").toFile()
        try {
            val source = directory.resolve("source.jar")
            val output = directory.resolve("output.jar")
            val nested = jar("Example.class", "META-INF/LICENSE", "META-INF/UPSTREAM.RSA",
                "natives/macos-arm64/libKinuvoTailcat.dylib", "natives/linux-x64/libKinuvoTailcat.so")
            ZipOutputStream(source.outputStream()).use { out ->
                out.writeEntry(ZipEntry("BOOT-INF/lib/native.jar").apply { method = ZipEntry.STORED }, nested)
                for (name in listOf("BOOT-INF/classes/natives/macos-arm64/libKinuvoTailcat.dylib",
                    "BOOT-INF/classes/natives/linux-x64/libKinuvoTailcat.so", "BOOT-INF/classes/natives/LICENSE.tailcat")) {
                    out.writeEntry(ZipEntry(name).apply { method = ZipEntry.DEFLATED }, "payload".toByteArray())
                }
            }
            assembleJar(source, output, emptyMap(), "macos", "arm64")
            ZipFile(output).use { zip ->
                assertNull(zip.getEntry("BOOT-INF/classes/natives/linux-x64/libKinuvoTailcat.so"))
                assertNotNull(zip.getEntry("BOOT-INF/classes/natives/LICENSE.tailcat"))
                val entry = zip.getEntry("BOOT-INF/lib/native.jar")
                assertEquals(ZipEntry.STORED, entry.method)
                assertEquals(setOf("Example.class", "META-INF/LICENSE", "natives/macos-arm64/libKinuvoTailcat.dylib"),
                    names(zip.getInputStream(entry).readBytes()))
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
