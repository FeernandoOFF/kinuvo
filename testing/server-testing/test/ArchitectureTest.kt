package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import com.lemonappdev.konsist.api.Konsist
import java.io.File
import kotlin.test.assertTrue

private class ArchitectureTestFixture {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    // Explicit paths avoid project discovery, which expects .git to be a directory.
    fun sources(directory: String) = File(root, directory).walkTopDown()
        .onEnter { it.name != "build" && !it.name.startsWith(".") }
        .filter { it.isDirectory && (it.name == "src" || it.name.startsWith("src@")) }
        .flatMap { Konsist.scopeFromExternalDirectory(it.absolutePath).files.asSequence() }.toList()
}

val ArchitectureTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ArchitectureTestFixture() } asContextForEach {
        test("clients import no server or harness") {
            with(it) {
                val files = sources("client")
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue(file.imports.none { it.name.startsWith("kinuvo.server.") || it.name.startsWith("kinuvo.harness.") }, file.path)
                }
            }
        }

        test("protocol imports no other kinuvo layer") {
            with(it) {
                val files = sources("protocol")
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue(file.imports.none { it.name.startsWith("kinuvo.") && !it.name.startsWith("kinuvo.protocol.") }, file.path)
                }
            }
        }

        test("view models do not import frame transport") {
            with(it) {
                val files = sources("client/app").filter { it.name.substringBeforeLast(".").endsWith("ViewModel") }
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue(file.imports.none { it.name in setOf("kinuvo.client.FrameConnection", "kinuvo.protocol.FrameConnection") }, file.path)
                }
            }
        }

        test("routes do not reach agent runtime") {
            with(it) {
                val files = sources("server/rpc")
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue("AgentRuntime" !in file.text && ".harness" !in file.text, file.path)
                }
            }
        }
    }
}
