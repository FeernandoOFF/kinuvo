package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals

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
}
