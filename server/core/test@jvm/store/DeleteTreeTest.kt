package kinuvo.server.store

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.plugin.createDirectories
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.TestHome
import kotlinx.io.files.Path
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertEquals
import kinuvo.protocol.agent.AgentId

private class DeleteTreeTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val DeleteTreeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DeleteTreeTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("deleting an agent keeps what its symlinks point to", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val agent = home.store.createAgent("work")
                    val shared = temporaryDirectories.create("shared-skill").also { Files.writeString(it.resolve("SKILL.md"), "keep") }
                    home.files.skills(AgentId("work")).createDirectories()
                    Files.createSymbolicLink(Paths.get(Path(home.files.skills(AgentId("work")), "linked").toString()), shared)
                    home.store.deleteAgent(agent)
                    assertEquals(false, home.files.agent(AgentId("work")).exists())
                    assertEquals("keep", Files.readString(shared.resolve("SKILL.md")))
                }
            }
        }

        test("private writes are owner only") {
            with(it) {
                val file = Path(TestHome().files.home, "secret.json")
                writeAtomically(file, "{}", private = true)
                assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(Paths.get(file.toString()))))
            }
        }
    }
}
