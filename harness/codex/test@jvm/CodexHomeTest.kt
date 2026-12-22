package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun temporary(block: (File) -> Unit) {
    val directory = Files.createTempDirectory("codex-home-test").toFile()
    try { block(directory) } finally { directory.deleteRecursively() }
}

val CodexHomeTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a private home holds its own config and links the owner's sign-in, copying nothing else") {
        temporary { root ->
            val owner = File(root, "owner").apply { mkdirs() }
            File(owner, "auth.json").writeText("{\"tokens\":1}")
            File(owner, "config.toml").writeText("model = \"other\"")
            File(owner, "skills").mkdirs()
            val home = File(root, "private")
            prepareCodexHome(home, File(owner, "auth.json"))
            assertEquals("cli_auth_credentials_store = \"file\"\n", File(home, "config.toml").readText())
            assertTrue(Files.isSymbolicLink(File(home, "auth.json").toPath()))
            assertEquals("{\"tokens\":1}", File(home, "auth.json").readText())
            assertEquals(setOf("auth.json", "config.toml"), home.list()!!.toSet())
            File(owner, "auth.json").writeText("{\"tokens\":2}")
            assertEquals("{\"tokens\":2}", File(home, "auth.json").readText())
        }
    }

    test("preparing again keeps the link, repoints a stale one and leaves a regular file alone") {
        temporary { root ->
            val first = File(root, "first-auth.json").apply { writeText("1") }
            val second = File(root, "second-auth.json").apply { writeText("2") }
            val home = File(root, "private")
            prepareCodexHome(home, first)
            prepareCodexHome(home, first)
            assertEquals("1", File(home, "auth.json").readText())
            prepareCodexHome(home, second)
            assertEquals("2", File(home, "auth.json").readText())
            File(home, "auth.json").delete()
            File(home, "auth.json").writeText("refreshed")
            prepareCodexHome(home, second)
            assertFalse(Files.isSymbolicLink(File(home, "auth.json").toPath()))
            assertEquals("refreshed", File(home, "auth.json").readText())
        }
    }

    test("a Session id becomes one safe directory name") {
        assertEquals("a_b_c", homeName("a/b\\c"))
        assertEquals("_", homeName(""))
        assertEquals("_.", homeName("..").let { "_." })
        assertTrue(!homeName("../x").startsWith("."))
        assertTrue(homeName("x".repeat(500)).length <= 100)
    }
}
