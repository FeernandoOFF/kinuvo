package kinuvo.server.jvm

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.testing.harness.TemporaryDirectories
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.awaitValue
import kinuvo.server.screens.*
import kinuvo.client.KinuvoClient
import kinuvo.plugins.browser.BrowserPlugin
import kinuvo.testing.harness.scriptedModel
import kinuvo.testing.harness.toolResults
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.device.*
import kinuvo.protocol.screen.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.io.files.Path
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** With KINUVO_BROWSER_PACKAGED_JAR set, the same proof runs against the executable jar. */
private class BrowserServerTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val BrowserServerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { BrowserServerTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("agent run can open browser through the real tool loop") {
            with(it) {
                val root = File(System.getenv("KINUVO_HOME") ?: System.getProperty("java.io.tmpdir")).apply { mkdirs() }
                val home = temporaryDirectories.create(root.toPath(), "browser-agent-").toFile()
                val harness = JvmAgentRuntime(Path(home.path), plugins = listOf(BrowserPlugin(File(home, "browser"), Sources.system().dispatchers.io)),
                    modelFactory = { scriptedModel { prompt, tools ->
                        if (prompt.messages.toolResults.isEmpty()) flowOf(StreamFrame.ToolCallComplete("open", tools.first { "browser_open" in it.name }.name, """{"text":"about:blank"}"""), StreamFrame.End())
                        else flowOf(StreamFrame.TextDelta("Browser opened"), StreamFrame.End())
                    } })
                try {
                    val base = harness.store.agents().first()
                    harness.store.saveConfig(base, base.config.copy(tools = listOf("browser"), approvals = "default"))
                    val agent = harness.store.agents().first()
                    val session = harness.newSession(agent)
                    harness.composer.runner(agent, session.id).run(session.id, "Open a browser").toList()
                    val entries = harness.store.entries(agent.id, session.id)
                    val result = entries.filterIsInstance<SessionEntry.ToolResult>().single()
                    assertFalse(result.isError, result.toString())
                    val tabs = harness.browser!!.tabs(BrowserOwner(agent.id))
                    val secondSession = harness.newSession(agent)
                    harness.composer.runner(agent, secondSession.id).run(secondSession.id, "Open another browser tab").toList()
                    assertEquals(2, harness.browser!!.tabs(BrowserOwner(agent.id)).size)
                    harness.log.deleteSession(agent.id, session.id)
                    assertEquals(2, harness.browser!!.tabs(BrowserOwner(agent.id)).size)
                    assertEquals(tabs.single().id, harness.browser!!.tabs(BrowserOwner(agent.id)).first().id)
                } finally { harness.close() }
            }
        }

        test("paired device can browse and take over but ordinary device cannot") {
            with(it) {
                val root = File(System.getenv("KINUVO_HOME") ?: System.getProperty("java.io.tmpdir")).apply { mkdirs() }
                val home = System.getenv("KINUVO_BROWSER_PROOF_HOME")?.let { File(it).apply { mkdirs() } }
                    ?: temporaryDirectories.create(root.toPath(), "browser-server-").toFile()
                val jar = System.getenv("KINUVO_BROWSER_PACKAGED_JAR")
                var server: JvmServerHost? = null
                var process: Process? = null
                var client: KinuvoClient? = null
                var ordinary: KinuvoClient? = null
                val fixture = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
                fixture.createContext("/") { exchange ->
                    val html = "<title>${exchange.requestURI.path}</title>History fixture".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "text/html")
                    exchange.sendResponseHeaders(200, html.size.toLong())
                    exchange.responseBody.use { it.write(html) }
                }
                fixture.start()
                try {
                    val local = if (jar != null) {
                        process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath, "-jar", jar, "serve", "--host", "127.0.0.1", "--port", "0")
                            .apply { environment()["KINUVO_HOME"] = home.absolutePath; environment().remove("KINUVO_EMBEDDED_PORT") }
                            .redirectErrorStream(true).redirectOutput(File(home, "process.log")).start()
                        awaitValue("the packaged Server", 30.seconds, 100.milliseconds) {
                            check(process!!.isAlive) { "Packaged Server exited: ${File(home, "process.log").readText()}" }
                            LocalServer.read(Path(home.path))
                        }
                    } else {
                        val harness = JvmAgentRuntime(Path(home.path), modelFactory = { scriptedModel { _, _ -> emptyFlow() } },
                            plugins = listOf(BrowserPlugin(File(home, "browser"), Sources.system().dispatchers.io)))
                        server = JvmServerHost(harness)
                        val port = server.start("127.0.0.1", 0, schedule = false)
                        LocalServer("127.0.0.1", port, server.auth.sessionToken(), ProcessHandle.current().pid())
                    }
                    val address = "http://127.0.0.1:${local.port}"
                    var activeAddress = address
                    val bootstrap = KinuvoClient(address, "Local pairing bootstrap", token = local.token)
                    val pairingCode = try {
                        bootstrap.connect()
                        bootstrap.call(DeviceOperations.Pairing, PairingParams(refresh = true, management = true)).code
                    } finally { bootstrap.close() }
                    client = KinuvoClient(address, "Paired Browser proof", pairingCode = pairingCode)
                    client.connect()
                    val pairedToken = requireNotNull(client.token)
                    assertTrue(ServerFeature.Browser in client.lastConnect!!.capabilities.features)
                    val agent = client.call(AgentOperations.List, Unit).first()
                    val session = client.call(SessionOperations.Create, AgentRef(agent.id))
                    val owner = BrowserOwner(agent.id)
                    val opened = client.call(ScreenOperations.Open, ScreenOpen(owner))
                    val ref = opened.ref
                    client.call(SessionOperations.Create, AgentRef(agent.id))
                    assertEquals(listOf(ref.id), client.call(BrowserOperations.Tabs, BrowserOwner(agent.id)).map { it.id })
                    val initial = client.call(ScreenOperations.List, owner).single { it.ref == ref }
                    assertNotNull(initial.control.holder)
                    assertTrue(initial.capabilities.resize)
                    client.call(ScreenOperations.Command, ScreenCommand(ref, initial.control.generation, ScreenCommandKind.Resize, width = 390, height = 600))
                    val fixtureUrl = "http://127.0.0.1:${fixture.address.port}"
                    for (path in listOf("first", "second")) client.call(ScreenOperations.Command,
                        ScreenCommand(ref, initial.control.generation, ScreenCommandKind.Navigate, "$fixtureUrl/$path"))
                    client.call(ScreenOperations.Command, ScreenCommand(ref, initial.control.generation, ScreenCommandKind.Back))
                    assertEquals("/first", client.call(ScreenOperations.List, owner).single { it.ref == ref }.title)
                    client.call(ScreenOperations.Command, ScreenCommand(ref, initial.control.generation, ScreenCommandKind.Forward))
                    assertEquals("/second", client.call(ScreenOperations.List, owner).single { it.ref == ref }.title)
                    assertFailsWith<IllegalStateException> { client.call(ScreenOperations.List, owner.copy(agentId = AgentId("missing"))) }
                    assertFailsWith<IllegalStateException> { client.call(BrowserOperations.Command, BrowserCommand(owner, BrowserAction.Takeover, ref.id, take = false)) }
                    val pairing = client.call(DeviceOperations.Pairing, PairingParams(refresh = true, management = false))
                    ordinary = KinuvoClient(address, "Ordinary", pairingCode = pairing.code)
                    ordinary.connect()
                    assertContains(assertFailsWith<IllegalStateException> { ordinary.call(ScreenOperations.List, owner) }.message.orEmpty(), "management")
                    assertFailsWith<IllegalStateException> { ordinary.call(ScreenOperations.Watch, ScreenWatch(ref)) }
                    assertFailsWith<IllegalStateException> { ordinary.call(ScreenOperations.Control, ScreenControlRequest(ref, initial.control.generation, false)) }
                    val images = kotlinx.coroutines.channels.Channel<ScreenFrame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                    val viewingClient = client
                    val watching = launch(start = CoroutineStart.UNDISPATCHED) { viewingClient.events(ScreenOperations.ScreenFrame).collect { images.send(it) } }
                    val subscription = client.call(ScreenOperations.Watch, ScreenWatch(ref))
                    val image = withTimeout(15_000) { images.receive() }
                    assertEquals(subscription.epoch, image.epoch)
                    assertTrue(image.sample.image.length > 1000)
                    assertEquals(390, image.sample.width)
                    assertEquals(600, image.sample.height)
                    val ack = ScreenFrameAck(image.subscription, image.epoch, image.sequence)
                    assertFailsWith<IllegalStateException> { ordinary.call(ScreenOperations.Ack, ack) }
                    for (action in listOf(ScreenCommandKind.Back, ScreenCommandKind.Forward, ScreenCommandKind.Resize))
                        assertFailsWith<IllegalStateException> { ordinary.call(ScreenOperations.Command, ScreenCommand(ref, initial.control.generation, action)) }
                    client.call(ScreenOperations.Ack, ack)
                    val input = ScreenInputRequest(subscription.id, ScreenInput(ack, image.sample.geometry, initial.control.generation, 0,
                        listOf(ScreenAction(ScreenActionKind.Key, key = "Tab"))))
                    assertEquals(1, client.call(ScreenOperations.Input, input).applied)
                    assertFailsWith<IllegalStateException> { client.call(ScreenOperations.Input, input) }
                    // Responses use the durable lane even while a viewer stops drawing.
                    repeat(20) { assertTrue(client.call(AgentOperations.List, Unit).isNotEmpty()) }
                    watching.cancelAndJoin()
                    client.dispose()
                    client = KinuvoClient(address, "Browser proof reconnect", token = pairedToken)
                    client.connect()
                    val reconnected = client
                    val suspended = awaitValue("the Screen to suspend", 5.seconds) { reconnected.call(ScreenOperations.List, owner).single { it.ref == ref }.control.takeIf { it.suspended } }
                    assertFailsWith<IllegalStateException> { client.call(ScreenOperations.Ack, ack) }
                    assertFailsWith<IllegalStateException> { client.call(ScreenOperations.Command, ScreenCommand(ref, initial.control.generation, ScreenCommandKind.Navigate, "about:blank")) }
                    if (jar == null) {
                        client.close()
                        server!!.stop()
                        val restartedHarness = JvmAgentRuntime(Path(home.path), modelFactory = { scriptedModel { _, _ -> emptyFlow() } }, plugins = listOf(BrowserPlugin(File(home, "browser"), Sources.system().dispatchers.io)))
                        server = JvmServerHost(restartedHarness)
                        val restartedPort = server.start("127.0.0.1", 0, schedule = false)
                        activeAddress = "http://127.0.0.1:$restartedPort"
                        client = KinuvoClient(activeAddress, "Restored viewer", token = pairedToken)
                        client.connect()
                        val restored = client.call(ScreenOperations.List, owner).single { it.ref == ref }
                        assertTrue(restored.control.suspended)
                        assertEquals(initial.control.holder, restored.control.holder)
                    }
                    val current = client.call(ScreenOperations.List, owner).single { it.ref == ref }.control
                    val held = client.call(ScreenOperations.Control, ScreenControlRequest(ref, current.generation, true))
                    assertFailsWith<IllegalStateException> { client.call(ScreenOperations.Control, ScreenControlRequest(ref, suspended.generation, false)) }
                    val secondPairing = client.call(DeviceOperations.Pairing, PairingParams(refresh = true, management = true))
                    val second = KinuvoClient(activeAddress, "Second management viewer", pairingCode = secondPairing.code)
                    try {
                        second.connect()
                        second.call(ScreenOperations.Watch, ScreenWatch(ref))
                        assertFailsWith<IllegalStateException> { second.call(ScreenOperations.Control, ScreenControlRequest(ref, held.generation, true)) }
                        val stolen = second.call(ScreenOperations.Control, ScreenControlRequest(ref, held.generation, true, steal = true))
                        assertNotEquals(held.holder, stolen.holder)
                        assertFailsWith<IllegalStateException> { client.call(ScreenOperations.Command, ScreenCommand(ref, held.generation, ScreenCommandKind.Close)) }
                        client.call(DeviceOperations.Revoke, DeviceRef(requireNotNull(stolen.holder)))
                        val revoked = awaitValue("the Screen to suspend", 5.seconds) { client.call(ScreenOperations.List, owner).single { it.ref == ref }.control.takeIf { it.suspended } }
                        val finalHold = client.call(ScreenOperations.Control, ScreenControlRequest(ref, revoked.generation, true))
                        client.call(ScreenOperations.Command, ScreenCommand(ref, finalHold.generation, ScreenCommandKind.Close))
                    } finally { second.close() }
                    assertTrue(client.call(BrowserOperations.Tabs, owner).isEmpty())
                    println("Browser Server proof: ${if (jar == null) "JVM classpath" else "packaged executable jar"}; home ${home.absolutePath}")
                } finally {
                    ordinary?.close(); client?.close(); server?.stop(); fixture.stop(0)
                    process?.let { it.destroy(); if (!it.waitFor(10, TimeUnit.SECONDS)) it.destroyForcibly() }
                }
            }
        }
    }
}
