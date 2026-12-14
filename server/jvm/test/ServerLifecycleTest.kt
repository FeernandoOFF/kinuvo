package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.plugin.ServerPlugin
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.*
import kinuvo.server.NetworkSecurity

private class ServerLifecycleTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ServerLifecycleTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServerLifecycleTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("runtime starts before any app gateway listener and network can start later") {
            val home = temporaryDirectories.create("runtime-before-network")
            val server = JvmServerHost(JvmAgentRuntime(Path(home.toString()), plugins = emptyList()))
            try {
                server.startRuntime(schedule = false)
                assertNull(server.gatewayPort)
                val port = server.startNetwork("127.0.0.1", emptyList())
                assertTrue(port > 0)
                assertEquals(port, server.gatewayPort)
                assertFailsWith<IllegalStateException> { server.startRuntime(schedule = false) }
                assertFailsWith<IllegalStateException> { server.startNetwork("127.0.0.1", emptyList()) }
            } finally { server.stop() }
        }

        test("failed host start closes installation and repeated stop does not close again") {
            with(it) {
                val home = temporaryDirectories.create("failed-server-start").toFile()
                var closes = 0
                val plugin = object : ServerPlugin {
                    override val definition = kinuvo.protocol.plugin.PluginDefinition("test.serverlifecycletest.1", "Test")
                    override suspend fun close() { closes++ }
                }
                val server = JvmServerHost(JvmAgentRuntime(Path(home.path), plugins = listOf(plugin)), network = NetworkSecurity("https://kinuvo.example.com"))
                try {
                    assertFailsWith<IllegalArgumentException> { server.start("0.0.0.0", 8787, schedule = false) }
                    assertEquals(1, closes)
                    assertTrue(java.io.File(home, "kinuvo.db").exists())
                    assertFalse(java.io.File(home, "kinuvo.db-wal").exists(), "closing the installation closes the database")
                    server.stop()
                    server.stop()
                    assertEquals(1, closes)
                } finally { server.stop(); home.deleteRecursively() }
            }
        }

        test("failed listener start closes installation") {
            with(it) {
                val home = temporaryDirectories.create("failed-listener-start").toFile()
                var closes = 0
                val plugin = object : ServerPlugin {
                    override val definition = kinuvo.protocol.plugin.PluginDefinition("test.serverlifecycletest.2", "Test")
                    override suspend fun close() { closes++ }
                }
                val server = JvmServerHost(JvmAgentRuntime(Path(home.path), plugins = listOf(plugin)), network = NetworkSecurity("https://kinuvo.example.com"))
                try {
                    java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { socket ->
                        assertFailsWith<Exception> { server.start("127.0.0.1", socket.localPort, schedule = false) }
                    }
                    assertEquals(1, closes)
                } finally { server.stop(); home.deleteRecursively() }
            }
        }
    }
}
