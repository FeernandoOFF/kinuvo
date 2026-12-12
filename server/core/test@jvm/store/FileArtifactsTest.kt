package kinuvo.server.store

import kinuvo.testing.testClock

import kotlin.random.Random

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.agent.AgentId
import kinuvo.server.TestHome
import kinuvo.server.artifacts.Artifacts
import kinuvo.server.artifacts.raised
import java.nio.file.Files
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class FileArtifactsTestFixture {
    val home = TestHome()
    val artifacts = Artifacts(FileArtifacts(home.files.artifacts), Random(0), testClock)
    val root = Path(home.files.artifacts.toString()).toAbsolutePath()
}

val FileArtifactsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { FileArtifactsTestFixture() } asContextForEach {
        test("links out of a folder are neither listed read nor written through", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val id = artifacts.createBundle(AgentId("main"), null, "App", mapOf("index.html" to "<p/>".encodeToByteArray())).id
                    val outside = root.resolveSibling("outside-${id}").also { it.createDirectories() }
                    outside.resolve("secret.txt").writeText("secret")
                    Files.createSymbolicLink(root.resolve(id).resolve("secret.txt"), outside.resolve("secret.txt"))
                    Files.createSymbolicLink(root.resolve(id).resolve("out"), outside)

                    assertEquals(listOf("index.html"), artifacts.raised.files(id).files.map { it.path })
                    assertFailsWith<IllegalStateException> { artifacts.raised.readFile(id, "secret.txt") }
                    assertFailsWith<IllegalStateException> { artifacts.raised.readFile(id, "out/secret.txt") }
                    assertFailsWith<IllegalArgumentException> { artifacts.raised.writeFiles(id, AgentId("main"), null, mapOf("out/new.txt" to byteArrayOf(1))) }
                    assertTrue(Files.notExists(outside.resolve("new.txt")))

                    artifacts.raised.delete(id)
                    assertEquals("secret", outside.resolve("secret.txt").toFile().readText())
                }
            }
        }

        test("a folder and the old layout list together", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val single = artifacts.create(AgentId("main"), null, "Old", "html", "<p>old</p>")
                    val bundle = artifacts.createBundle(AgentId("main"), null, "New", mapOf("index.html" to "<p>new</p>".encodeToByteArray())).id
                    assertEquals(setOf(single.id, bundle), artifacts.list().map { it.id }.toSet())
                    assertEquals("<p>old</p>", artifacts.raised.get(single.id).content)
                    assertEquals("<p>new</p>", artifacts.raised.get(bundle).content)
                }
            }
        }
    }
}
