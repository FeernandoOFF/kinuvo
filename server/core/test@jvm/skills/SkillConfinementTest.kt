package kinuvo.server.skills

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.TestHome
import kinuvo.server.plugin.writeAtomically
import kinuvo.protocol.agent.ConfigScope
import kotlinx.io.files.Path
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

private class SkillConfinementTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val SkillConfinementTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SkillConfinementTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("symlinks cant lead out of a skill", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val outside = temporaryDirectories.create("outside").also { Files.writeString(it.resolve("secret"), "s") }
                    val dir = Path(home.files.skills(home.agent.id), "notes")
                    writeAtomically(Path(dir, "SKILL.md"), "---\nname: notes\ndescription: x\n---\n")
                    Files.createSymbolicLink(Paths.get(Path(dir, "refs").toString()), outside)
                    val skill = home.skills.load(home.agent).single { it.name == "notes" }

                    assertFailsWith<IllegalArgumentException> { home.skills.readFile(skill, "refs/secret") }
                    assertFailsWith<IllegalArgumentException> {
                        home.skills.save(home.agent, ConfigScope.Agent, "notes", "---\nname: notes\ndescription: x\n---\n", mapOf("refs/new" to "x"))
                    }
                    assertFalse(Files.exists(outside.resolve("new")))
                }
            }
        }
    }
}
