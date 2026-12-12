package kinuvo.server.embedded

import kinuvo.protocol.agent.AgentOperations
import kinuvo.testing.testNow

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.deleteTree
import kinuvo.server.devices.*
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.testing.harness.*

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.client.KinuvoClient
import kinuvo.server.store.*
import kinuvo.protocol.*
import kinuvo.protocol.device.*
import kinuvo.protocol.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.*
import kotlin.uuid.Uuid
import kinuvo.server.DeviceAuth
import kinuvo.server.NetworkListener
import kinuvo.server.providers.ModelProvider

/** The phone's Server shared on the network, which needs the JVM and Android listener. */
private class SharedServerTestFixture {
    val home = Path(SystemTemporaryDirectory, "kinuvo-shared-${Uuid.random()}")
    inner class ProviderFixture : TestModelProvider  {
        override val id = "test"
        override suspend fun models() = listOf(ModelInfo("local"))
        override fun model(config: AgentConfig) = scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("Reply."), StreamFrame.End()) }
    }
    val provider = ProviderFixture()

    fun cleanup() { deleteTree(home) }
}

val SharedServerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SharedServerTestFixture() } closeWith { cleanup() } asContextForEach {
        test("other devices pair over the network while the app keeps its own connection") {
            with(it) {
                withTimeout(10_000) {
                    val auth = DeviceAuth(Path(home, "server-devices.json")) { testNow() }
                    val server = EmbeddedServerHost.create(home, listOf(provider), continuous = true, peers = { SharedPeers(it, auth) }, modelSources = { listOf(provider) })
                    val listener = NetworkListener(server.runtime, auth)
                    val port = listener.start("127.0.0.1", listOf(0))
                    val app = KinuvoClient("local://kinuvo", "Pixel", token = server.token, connection = server::connect, deviceTools = { setOf(DeviceToolKind.Computer) })
                    var remote: KinuvoClient? = null
                    try {
                        app.connect()
                        assertTrue(app.lastConnect!!.management)
                        val code = app.call(DeviceOperations.Pairing, PairingParams()).code
                        remote = KinuvoClient("ws://127.0.0.1:$port/ws", "Laptop", pairingCode = code).also { it.connect() }
                        assertEquals("default", remote.call(AgentOperations.List, Unit).single().id.value)
                        assertEquals(listOf("Laptop"), app.call(DeviceOperations.Paired, Unit).map { it.name })
                        assertEquals(listOf("Pixel"), server.runtime.harness.computers.list().map { it.name })
                        auth.pairable = false
                        assertFailsWith<IllegalStateException> { app.call(DeviceOperations.Pairing, PairingParams()) }
                    } finally { remote?.close(); app.close(); listener.stop(); server.close() }
                }
            }
        }
    }
}
