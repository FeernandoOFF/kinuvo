package kinuvo.cli

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.testing.harness.TemporaryDirectories
import com.github.ajalt.clikt.core.CliktError
import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
import kinuvo.plugins.cua.DesktopComputer
import kinuvo.plugins.cua.Driver
import kinuvo.server.jvm.JvmAgentRuntime
import kinuvo.server.jvm.JvmServerHost
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.*
import kinuvo.protocol.computer.*
import kinuvo.protocol.device.*
import kinuvo.protocol.screen.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.io.files.Path
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.*

private class ComputerTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ComputerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ComputerTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("cli desktop supports live view input and takeover through screens") {
            with(it) {
                withTimeout(10_000) {
                    val home = temporaryDirectories.create("kinuvo-cli-computer").toFile()
                    val server = JvmServerHost(JvmAgentRuntime(Path(home.path), plugins = emptyList()))
                    val calls = mutableListOf<Pair<String, JsonObject>>()
                    val png = java.io.ByteArrayOutputStream().also {
                        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(4, 2, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it)
                    }.toByteArray()
                    var closed = false
                    var awake = false
                    val driver = object : Driver {
                        override fun keepAwake(active: Boolean) { awake = active }
                        override suspend fun call(tool: String, args: JsonObject): JsonObject {
                            calls += tool to args
                            return if (tool == "get_desktop_state") buildJsonObject {
                                put("capture_id", "desktop-1"); put("screen_width", 1200); put("screen_height", 800)
                                put("screenshot_png_b64", Base64.encode(png))
                            } else JsonObject(emptyMap())
                        }
                        override fun close() { closed = true }
                    }
                    server.startRuntime(schedule = false)
                    assertNull(server.gatewayPort)
                    val desktop = CliComputer(server, DesktopComputer { driver })
                    val bootstrap = KinuvoClient("local://kinuvo", "Bootstrap", transport = DirectTransport(server.runtime.operations, server.auth.sessionToken(), backgroundScoped = true))
                    val code = try { bootstrap.connect(); bootstrap.call(DeviceOperations.Pairing, PairingParams(refresh = true, management = true)).code } finally { bootstrap.close() }
                    val observer = KinuvoClient("local://kinuvo", "Observer", pairingCode = code, transport = DirectTransport(server.runtime.operations, "", backgroundScoped = true))
                    try {
                        assertNotNull(observer.connect().deviceId)
                        assertEquals(emptyList(), observer.call(ComputerOperations.List, Unit))
                        desktop.connect()
                        assertNull(server.gatewayPort)
                        val computer = observer.call(ComputerOperations.List, Unit).single()
                        assertEquals("Server desktop", computer.name)
                        assertTrue(computer.available)
                        val ref = ScreenRef("computer", computer.id)
                        val frames = async(start = CoroutineStart.UNDISPATCHED) { observer.events(ScreenOperations.ScreenFrame).first() }
                        val watch = observer.call(ScreenOperations.Watch, ScreenWatch(ref))
                        val frame = frames.await()
                        assertEquals(watch.id, frame.subscription)
                        assertFalse(awake)
                        observer.call(ScreenOperations.Ack, ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence))
                        val generation = observer.call(ScreenOperations.List, null).single { it.ref == ref }.control.generation
                        val held = observer.call(ScreenOperations.Control, ScreenControlRequest(ref, generation, true))
                        assertTrue(awake)
                        assertEquals(ComputerControl.User, observer.call(ComputerOperations.List, Unit).single().control)
                        val input = observer.call(ScreenOperations.Input, ScreenInputRequest(watch.id, ScreenInput(ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence),
                            frame.sample.geometry, held.generation, 0, listOf(ScreenAction(ScreenActionKind.Key, key = "ctrl+a")))))
                        assertEquals(1, input.applied, input.message)
                        assertEquals(listOf("ctrl", "a"), calls.first { it.first == "hotkey" }.second["keys"]?.jsonArray?.map { it.jsonPrimitive.content })
                        observer.call(ScreenOperations.Control, ScreenControlRequest(ref, held.generation, false))
                        assertFalse(awake)
                        assertEquals(ComputerControl.Idle, observer.call(ComputerOperations.List, Unit).single().control)
                        observer.call(ScreenOperations.Unwatch, watch.id)
                        desktop.close()
                        while (observer.call(ComputerOperations.List, Unit).single().available) delay(10)
                        assertTrue(closed)
                    } finally {
                        server.stop(); desktop.close(); observer.close(); home.deleteRecursively()
                    }
                }
            }
        }

        test("temporary local access is authorised without an app gateway listener") {
            val home = temporaryDirectories.create("kinuvo-cli-local")
            val server = JvmServerHost(JvmAgentRuntime(Path(home.toString()), plugins = emptyList()))
            withLocalServer(server) { client ->
                assertNull(server.gatewayPort)
                val connected = assertNotNull(client.lastConnect)
                assertTrue(connected.management)
                val device = assertNotNull(connected.deviceId)
                assertEquals(device, server.auth.deviceOf(requireNotNull(client.token)))
                assertTrue(client.call(AgentOperations.List, Unit).isNotEmpty())
                assertNotNull(client.call(DeviceOperations.Pairing, PairingParams(refresh = true, management = true)))
                assertNull(server.gatewayPort)
            }
        }

        test("missing driver does not register a computer") {
            with(it) {
                val home = temporaryDirectories.create("kinuvo-cli-no-computer").toFile()
                val server = JvmServerHost(JvmAgentRuntime(Path(home.path), plugins = emptyList()))
                try {
                    val error = assertFailsWith<CliktError> { CliComputer(server, DesktopComputer(connect = null)) }
                    assertContains(error.message.orEmpty(), "Computer use needs")
                    assertTrue(server.auth.toolDevices().isEmpty())
                } finally { server.stop(); home.deleteRecursively() }
            }
        }
    }
}
