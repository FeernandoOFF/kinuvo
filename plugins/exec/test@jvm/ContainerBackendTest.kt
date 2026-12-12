package kinuvo.plugins.exec

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.onlyIfEnv
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kinuvo.protocol.agent.AgentId

private class ContainerBackendTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    /** Needs a running podman/docker; KINUVO_CONTAINER=1 to enable. */
}

val ContainerBackendTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ContainerBackendTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("mount points are unique") {
            with(it) {
                assertEquals(
                    listOf("/workspace/app", "/workspace/app-2", "/workspace/lib"),
                    ContainerBackend.mountPoints(listOf(File("/a/app"), File("/b/app"), File("/c/lib"))),
                )
            }
        }

        test("runs in isolated container with workspace mounted", testConfig = TestConfig.onlyIfEnv("KINUVO_CONTAINER")) {
            with(it) {
                val ws = temporaryDirectories.create("harness-cws").toFile().canonicalFile
                File(ws, "host.txt").writeText("from host")
                val id = "test-${System.nanoTime()}"
                val backend = ContainerBackend(AgentId(id), listOf(ws), "docker.io/library/debian:stable-slim", network = false, env = mapOf("GREETING" to "hola"), io = Sources.system().dispatchers.io)
                runBlocking {
                    try {
                        val root = backend.roots.single()
                        assertEquals("from host", backend.read("host.txt"))
                        backend.write("made/in.txt", "from container")
                        assertEquals("from container", File(ws, "made/in.txt").readText())
                        assertEquals("$root hola", backend.run("echo \"$(pwd) \$GREETING\"", null, 30.seconds).output)
                        val net = backend.run("getent hosts example.com || echo no-network", null, 30.seconds).output
                        assertTrue("no-network" in net, net)
                    } finally {
                        runProcess(Sources.system().dispatchers.io, listOf(ContainerBackend.detectRuntime(), "rm", "-f", "kinuvo-$id"), timeout = 60.seconds)
                    }
                }
            }
        }
    }
}
