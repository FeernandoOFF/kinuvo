package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun dir(parent: File, name: String) = File(parent, name).apply { mkdirs() }

private fun File.repo() = also { File(it, ".git").mkdirs() }

val CodexTurnHostTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("the workspace and its git root are trusted, and nothing else") {
        val base = Files.createTempDirectory("workspaces").toFile().canonicalFile
        try {
            val home = dir(base, "home")
            val repo = dir(home, "projects/app").repo()
            val inside = dir(repo, "service")
            assertEquals(listOf(inside.path, repo.path), trustedWorkspaces(inside.path, listOf(home)))
            assertEquals(listOf(repo.path), trustedWorkspaces(repo.path, listOf(home)))
            val plain = dir(home, "scratch")
            assertEquals(listOf(plain.path), trustedWorkspaces(plain.path, listOf(home)))
        } finally {
            base.deleteRecursively()
        }
    }

    test("the owner's home, its ancestors and the parent of their Codex home are never trusted, so their own config never loads") {
        val base = Files.createTempDirectory("workspaces").toFile().canonicalFile
        try {
            val home = dir(base, "users/me").repo()
            val codexParent = dir(base, "elsewhere")
            val shielded = listOf(home, codexParent)
            assertEquals(emptyList(), trustedWorkspaces(home.path, shielded))
            assertEquals(emptyList(), trustedWorkspaces(home.parentFile.path, shielded))
            assertEquals(emptyList(), trustedWorkspaces(base.path, shielded))
            assertEquals(emptyList(), trustedWorkspaces(codexParent.path, shielded))
            val inside = dir(home, "projects/app")
            assertEquals(listOf(inside.path), trustedWorkspaces(inside.path, shielded))
            val ancestorRepo = dir(base, "users").repo()
            assertEquals(listOf(inside.path), trustedWorkspaces(inside.path, shielded))
            assertEquals(emptyList(), trustedWorkspaces(ancestorRepo.path, shielded))
        } finally {
            base.deleteRecursively()
        }
    }

    test("the helper runs on an explicit absolute class path, with the JVM's option variables cleared") {
        val java = File("/jdk/bin/java")
        val flat = defaultHelperCommand(File("/data/codex-helper"), java, "/app/a.jar:relative/b.jar::.", listOf("file:/app/a.jar", "file:/app/a.jar"))
        val cwd = File("").absolutePath
        assertEquals(listOf("-cp", "/app/a.jar:$cwd/relative/b.jar:$cwd/.", "kinuvo.harness.codex.CodexHookHelper"), flat.takeLast(3))
        assertEquals(listOf("/usr/bin/env", "-u", "JAVA_TOOL_OPTIONS", "-u", "JDK_JAVA_OPTIONS", "-u", "_JAVA_OPTIONS", "-u", "CLASSPATH", "/jdk/bin/java"), flat.take(10))
        assertTrue("-XX:-UsePerfData" in flat)
    }

    test("from an executable jar the helper's nested jars are extracted once into a directory named by their content, never loaded through the jar's loader") {
        val base = Files.createTempDirectory("helper-jars").toFile().canonicalFile
        try {
            val outer = File(base, "lib/kinuvo.jar").apply { parentFile.mkdirs() }
            fun pack(codex: String) = ZipOutputStream(outer.outputStream()).use { zip ->
                for ((name, text) in mapOf("BOOT-INF/lib/codex-jvm.jar" to codex, "BOOT-INF/lib/kotlin-stdlib-2.jar" to "stdlib")) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
            val nested = listOf("jar:nested:${outer.path}/!BOOT-INF/lib/codex-jvm.jar!/", "jar:nested:${outer.path}/!BOOT-INF/lib/kotlin-stdlib-2.jar!/")
            val root = File(base, "data/codex-helper")
            fun command() = defaultHelperCommand(root, File("/jdk/bin/java"), outer.path, nested)
            fun classPath(command: List<String>) = command[command.indexOf("-cp") + 1].split(File.pathSeparator)

            pack("codex one")
            val first = command()
            val jars = classPath(first)
            assertEquals(listOf("codex-jvm.jar", "kotlin-stdlib-2.jar"), jars.map { File(it).name })
            assertTrue(jars.all { File(it).isAbsolute && File(it).parentFile.parentFile == root && File(it).isFile })
            assertEquals("codex one", File(jars[0]).readText())
            assertEquals("kinuvo.harness.codex.CodexHookHelper", first.last())
            assertTrue(first.none { it.startsWith("-Dloader") || "PropertiesLauncher" in it || "BOOT-INF" in it })
            assertEquals(first, command())

            val outside = File(base, "outside/keep.txt").apply { parentFile.mkdirs(); writeText("keep") }
            Files.createSymbolicLink(File(root, "linked").toPath(), outside.parentFile.toPath())
            pack("codex two")
            val second = classPath(command())
            assertEquals("codex two", File(second[0]).readText())
            assertTrue(outside.isFile, "cleaning old directories never follows a link")
            assertEquals(listOf(File(second[0]).parentFile.name), root.list()!!.toList(), "a changed helper replaces the old directory")
        } finally {
            base.deleteRecursively()
        }
    }
}
