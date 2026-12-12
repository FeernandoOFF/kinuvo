package kinuvo.server.knowledge

import kinuvo.testing.testClock

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.TestHome
import kinuvo.server.store.FileKnowledgeChangeLog
import kinuvo.server.store.MarkdownKnowledgeSource
import kotlinx.io.files.Path
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull

private class KnowledgeConfinementTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val KnowledgeConfinementTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { KnowledgeConfinementTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("symlinked folders cant lead out of the vault", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val root = Path(home.files.home, "vault")
                    val outside = temporaryDirectories.create("outside")
                    Files.createDirectories(Paths.get(root.toString()))
                    Files.createSymbolicLink(Paths.get(root.toString(), "Projects"), outside)
                    val source = MarkdownKnowledgeSource(root)
                    val knowledge = Knowledge({ source }, FileKnowledgeChangeLog(home.files.knowledgeChanges), clock = testClock)
                    assertFailsWith<IllegalArgumentException> { knowledge.create("project", "Outside") }
                    assertFalse(Files.exists(outside.resolve("Outside.md")))
                }
            }
        }

        test("searches ignore escaping files and symlink cycles", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val root = temporaryDirectories.create("vault")
                    val outside = Files.createTempFile("outside", ".md")
                    Files.writeString(outside, "Private text")
                    Files.createSymbolicLink(root.resolve("Private.md"), outside)
                    Files.createSymbolicLink(root.resolve("Cycle"), root)
                    val source = MarkdownKnowledgeSource(Path(root.toString()))
                    assertTrue(source.search("").isEmpty())
                    assertNull(source.read("Private"))
                    assertFalse("Private" in source.schema().types.map { it.key })
                }
            }
        }
    }
}
