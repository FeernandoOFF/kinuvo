@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

@file:kinuvo.testing.RealTime

package kinuvo.cli

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import com.agentclientprotocol.agent.v2.Agent
import com.agentclientprotocol.client.v2.*
import com.agentclientprotocol.model.ElicitationContentValue
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.v2.*
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.transport.StdioTransport
import kinuvo.gateways.acp.KinuvoAgent
import kinuvo.gateways.acp.acpDispatch
import kinuvo.client.KinuvoClient
import kinuvo.server.jvm.JvmAgentRuntime
import kinuvo.server.jvm.JvmServerHost
import kinuvo.providers.codex.CodexProvider
import kinuvo.providers.codex.CodexAuth
import kinuvo.server.plugin.PrivateFile
import kinuvo.testing.harness.scriptedModel
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kinuvo.testing.harness.*
import java.util.concurrent.CopyOnWriteArrayList
import kinuvo.server.jvm.LocalServer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import kotlin.test.*
import kinuvo.server.providers.ModelProviders
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId

private val systemSources = Sources.system()

private class AcpServerTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val AcpServerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AcpServerTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("native server reply reaches sdk client") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-native-acp").toFile()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(dir.path, "none.json"))))), modelFactory = { scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("native ACP reply"), StreamFrame.End()) } }, sources = systemSources))
                var native: KinuvoClient? = null
                var agentProtocol: Protocol? = null
                var clientProtocol: Protocol? = null
                try {
                    withTimeout(20000) {
                        val port = server.start("127.0.0.1", 0, schedule = false)
                        val connection = KinuvoClient("http://127.0.0.1:$port", "acp-test", server.auth.sessionToken())
                        native = connection; connection.connect()
                        val incoming = Channel<String>(Channel.UNLIMITED)
                        val outgoing = Channel<String>(Channel.UNLIMITED)
                        val ap = Protocol(scope, StdioTransport(scope, Dispatchers.Default, incoming.receiveAsFlow(), outgoing::send))
                        val cp = Protocol(scope, StdioTransport(scope, Dispatchers.Default, outgoing.receiveAsFlow(), incoming::send))
                        agentProtocol = ap; clientProtocol = cp
                        Agent(ap, KinuvoAgent(connection.acpDispatch(), AgentId("default")))
                        val client = Client(cp, object : ElicitationHandler {
                            override suspend fun createElicitation(request: CreateElicitationRequest): CreateElicitationResponse = error("Unexpected form")
                        })
                        ap.start(); cp.start()
                        client.initialize(ClientInfo(PROTOCOL_VERSION_V2, Implementation("integration", "1")))
                        val session = client.newSession(dir.path)
                        session.prompt(listOf(ContentBlock.Text("hello")))
                        val updates = mutableListOf<SessionUpdate>()
                        session.updates.takeWhile { update ->
                            updates.add(update.update)
                            val state = (update.update as? SessionUpdate.StateUpdate)?.state
                            state !is StateUpdate.Idle
                        }.collect()
                        assertTrue(updates.filterIsInstance<SessionUpdate.AgentMessage>().any { it.message.toString().contains("native ACP reply") })
                        assertTrue(updates.any { it is SessionUpdate.UserMessage })
                    }
                } finally {
                    agentProtocol?.close(); clientProtocol?.close(); scope.cancel(); native?.close(); server.stop(); dir.deleteRecursively()
                }
            }
        }
        test("ACP process uses running HTTP Server and writes only ACP frames to stdout") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-acp-http-stdio").toFile()
                val server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path),
                    providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(dir.path, "none.json"))))),
                    modelFactory = { scriptedModel { prompt, _ ->
                        if (prompt.messages.toString().contains("wait-for-cancel")) flow { awaitCancellation() }
                        else when (prompt.messages.toolResults.size) {
                            0 -> flowOf(StreamFrame.ToolCallComplete("question", "ask_user", """{"questions":[{"id":"name","label":"Name","kind":"text"}]}"""), StreamFrame.End())
                            1 -> flowOf(StreamFrame.ToolCallComplete("approval", "skill_manage", """{"action":"create","name":"acp","content":"---\nname: acp\ndescription: ACP\n---\nbody"}"""), StreamFrame.End())
                            else -> flowOf(StreamFrame.TextDelta("HTTP ACP reply"), StreamFrame.End())
                        }
                    } }, sources = systemSources))
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                var process: Process? = null
                var protocol: Protocol? = null
                try {
                    withTimeout(30_000) {
                        server.start("127.0.0.1", 0, schedule = false)
                        server.advertise()
                        val advertised = LocalServer.read(Path(dir.path))
                        val classpath = System.getProperty("kinuvo.test.classpath")
                        assertTrue(classpath.isNotEmpty())
                        val child = ProcessBuilder(java.io.File(System.getProperty("java.home"), "bin/java").path,
                            "-cp", classpath, "kinuvo.cli.MainKt", "acp", "--agent", "default")
                            .apply { environment()["KINUVO_HOME"] = dir.path; environment()["KINUVO_LOG_LEVEL"] = "INFO" }
                            .redirectError(dir.resolve("stderr.log")).start()
                        process = child
                        val stdout = CopyOnWriteArrayList<String>()
                        val incoming = Channel<String>(Channel.UNLIMITED)
                        val reader = scope.launch(Dispatchers.IO) {
                            child.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
                                stdout += line
                                incoming.send(line)
                            } }
                            incoming.close()
                        }
                        val peer = Protocol(scope, StdioTransport(scope, Dispatchers.IO, incoming.receiveAsFlow(), { frame ->
                            withContext(Dispatchers.IO) { child.outputStream.write((frame + "\n").toByteArray()); child.outputStream.flush() }
                        }))
                        protocol = peer
                        val question = CompletableDeferred<Unit>()
                        val approval = CompletableDeferred<Unit>()
                        val client = Client(peer, object : ElicitationHandler {
                            override suspend fun createElicitation(request: CreateElicitationRequest): CreateElicitationResponse {
                                question.complete(Unit)
                                return CreateElicitationResponse(ElicitationAction.Accept(mapOf("name" to ElicitationContentValue.StringValue("Ada"))))
                            }
                        })
                        peer.start()
                        client.initialize(ClientInfo(PROTOCOL_VERSION_V2, Implementation("stdio-http-test", "1")))
                        val session = client.newSession(dir.path, operations = object : ClientSessionOperations {
                            override suspend fun requestPermission(request: RequestPermissionRequest): RequestPermissionResponse {
                                approval.complete(Unit)
                                return RequestPermissionResponse(RequestPermissionOutcome.Selected(request.options.first().optionId))
                            }
                        })
                        val updates = Channel<SessionUpdate>(Channel.UNLIMITED)
                        val collecting = scope.launch { session.updates.collect { updates.send(it.update) } }
                        session.prompt(listOf(ContentBlock.Text("hello")))
                        question.await(); approval.await()
                        suspend fun idle(): StateUpdate.Idle {
                            while (true) {
                                val update = updates.receive()
                                val state = (update as? SessionUpdate.StateUpdate)?.state
                                if (state is StateUpdate.Idle) return state
                            }
                        }
                        idle()
                        session.prompt(listOf(ContentBlock.Text("wait-for-cancel")))
                        session.cancel()
                        assertEquals(StopReason.Cancelled, idle().stopReason)
                        assertEquals(advertised, LocalServer.read(Path(dir.path)))
                        collecting.cancelAndJoin()
                        peer.close(); child.outputStream.close()
                        assertEquals(0, runInterruptible(Dispatchers.IO) { child.waitFor() })
                        reader.join()
                        assertTrue(stdout.isNotEmpty())
                        stdout.forEach { line ->
                            val frame = ProtocolJson.parseToJsonElement(line).jsonObject
                            assertEquals("2.0", frame["jsonrpc"]?.jsonPrimitive?.content, line)
                            assertTrue("method" in frame || "result" in frame || "error" in frame, line)
                        }

                    }
                } finally {
                    protocol?.close(); process?.destroyForcibly(); scope.cancel(); server.stop()
                }
            }
        }

    }
}
