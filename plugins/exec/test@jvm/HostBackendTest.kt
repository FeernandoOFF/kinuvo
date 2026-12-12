package kinuvo.plugins.exec

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private class HostBackendTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val root = temporaryDirectories.create("ws").toFile().canonicalFile
    val backend = HostBackend(listOf(root), Sources.system().dispatchers.io)
    val tools = execTools(backend).associateBy { it.descriptor.name }
    suspend fun call(tool: String, vararg pairs: Pair<String, Any>) = tools.getValue(tool).execute(buildJsonObject {
        pairs.forEach { (k, v) -> if (v is Int) put(k, v) else put(k, v.toString()) }
    })
}

val HostBackendTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { HostBackendTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("shell runs in workspace and reports exit code", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    File(root, "sub").mkdirs()
                    assertEquals("[exit code 0]\n${root.path}/sub", call("shell", "command" to "pwd", "cwd" to "sub"))
                    assertTrue(call("shell", "command" to "echo oops >&2; exit 3").startsWith("[exit code 3]\noops"))
                }
            }
        }

        test("staging writes binary ignores it and drops old files", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val dir = File(root, ".kinuvo/attachments").apply { mkdirs() }
                    val old = File(dir, "old.txt").apply { writeText("old"); setLastModified(System.currentTimeMillis() - 40L * 24 * 3600 * 1000) }
                    val bytes = ByteArray(300_000) { it.toByte() }
                    val path = backend.stage("id-it's.bin", bytes)
                    assertEquals("${root.path}/.kinuvo/attachments/id-it's.bin", path)
                    assertTrue(File(path).readBytes().contentEquals(bytes))
                    assertEquals(setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE), java.nio.file.Files.getPosixFilePermissions(File(path).toPath()))
                    assertEquals("*\n", File(dir, ".gitignore").readText())
                    assertTrue(!old.exists())
                }
            }
        }

        test("shell times out and truncates", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val r = backend.run("sleep 5", null, 1.seconds)
                    assertTrue(r.timedOut)
                    val long = backend.run("seq 1 100000", null, 10.seconds).output
                    assertTrue(long.length < 32_000 && long.startsWith("1\n") && long.endsWith("100000") && "lines omitted" in long)
                }
            }
        }

        test("whole reads keep long files", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val page = "<html>\n" + (1..5_000).joinToString("\n") { "<p>line $it</p>" } + "\n</html>"
                    File(root, "report.html").writeText(page)
                    assertEquals(page, backend.read("report.html", 5_000_000, whole = true))
                    assertTrue("omitted" in backend.read("report.html"))
                    assertTrue("larger" in assertFailsWith<IllegalStateException> { backend.read("report.html", 1_000, whole = true) }.message!!)
                    Files.createSymbolicLink(File(root, "hosts").toPath(), File("/etc/hosts").toPath())
                    assertTrue("outside" in assertFailsWith<IllegalStateException> { backend.read("hosts") }.message!!)
                    File(root, "inside").let { Files.createSymbolicLink(it.toPath(), File(root, "report.html").toPath()) }
                    assertEquals(page, backend.read("inside", 5_000_000, whole = true))
                }
            }
        }

        test("binary files and folders can be read for artifacts", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val wasm = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0, -1, -2, 10, 13)
                    File(root, "dist/pkg").mkdirs()
                    File(root, "dist/pkg/m.wasm").writeBytes(wasm)
                    File(root, "dist/index.html").writeText("<p/>")
                    assertEquals(wasm.toList(), backend.readBytes("dist/pkg/m.wasm", 1_000).toList())
                    assertTrue("larger" in assertFailsWith<IllegalStateException> { backend.readBytes("dist/pkg/m.wasm", 4) }.message!!)
                    Files.createSymbolicLink(File(root, "hosts").toPath(), File("/etc/hosts").toPath())
                    assertTrue("outside" in assertFailsWith<IllegalStateException> { backend.readBytes("hosts", 1_000_000) }.message!!)
                    assertEquals(listOf("index.html", "pkg/m.wasm"), backend.list("dist", null, 100))
                    assertEquals(emptyList(), backend.list("dist/index.html", null, 100))
                }
            }
        }

        test("file tools round trip and stay in workspace", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    call("write_file", "path" to "a/b.txt", "content" to "one\ntwo 'quoted'\nthree")
                    assertEquals("2\ttwo 'quoted'", call("read_file", "path" to "a/b.txt", "offset" to 2, "limit" to 1).lines().first())
                    call("edit_file", "path" to "a/b.txt", "old" to "two", "new" to "TWO")
                    assertEquals("one\nTWO 'quoted'\nthree", File(root, "a/b.txt").readText())
                    assertFailsWith<IllegalArgumentException> { call("edit_file", "path" to "a/b.txt", "old" to "missing", "new" to "x") }
                    assertEquals("a/b.txt", call("list_files", "glob" to "**/*.txt"))
                    assertFailsWith<IllegalArgumentException> { call("read_file", "path" to "../etc/passwd") }
                    assertFailsWith<IllegalArgumentException> { call("write_file", "path" to "/tmp/outside.txt", "content" to "x") }
                }
            }
        }

        test("edits preserve complete text and line endings", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val large = "start\r\n" + (1..10_000).joinToString("\r\n") { "line $it: café 雪" } + "\r\nunique target\r\nend\r\n"
                    for (original in listOf(large, "unique target\n\n", "unique target\r\nsecond\r\n", "unique target\rsecond\r", "unique target")) {
                        val file = File(root, "edit.txt").apply { writeText(original) }
                        assertEquals(original, backend.read("edit.txt", whole = true))
                        call("edit_file", "path" to "edit.txt", "old" to "unique target", "new" to "replacement")
                        assertEquals(original.replace("unique target", "replacement"), file.readText())
                    }
                    val empty = File(root, "empty.txt").apply { writeText("") }
                    assertEquals("", backend.read(empty.name, whole = true))
                }
            }
        }

        test("refused edits leave files unchanged", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val large = File(root, "large.txt").apply { writeText("target\n" + "x".repeat(2_000_000)) }
                    val before = large.readBytes()
                    assertFailsWith<IllegalStateException> { call("edit_file", "path" to large.name, "old" to "target", "new" to "edited") }
                    kotlin.test.assertContentEquals(before, large.readBytes())
                    val invalid = File(root, "invalid.txt").apply { writeBytes("target".toByteArray() + byteArrayOf(0xC3.toByte())) }
                    val bytes = invalid.readBytes()
                    assertFailsWith<CharacterCodingException> { call("edit_file", "path" to invalid.name, "old" to "target", "new" to "edited") }
                    kotlin.test.assertContentEquals(bytes, invalid.readBytes())
                    val exact = File(root, "exact.txt").apply { writeText("café\r\n") }
                    assertEquals(exact.readText(), backend.read(exact.name, exact.length().toInt(), whole = true))
                    assertFailsWith<IllegalStateException> { backend.read(exact.name, exact.length().toInt() - 1, whole = true) }
                }
            }
        }
    }
}
