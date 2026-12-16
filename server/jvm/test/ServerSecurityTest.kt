@file:RealTime

package kinuvo.server.jvm

import kinuvo.testing.RealTime
import java.net.Socket

import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.testing.testNow
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.rpc.serverRoutes
import kinuvo.server.devices.*
import io.ktor.client.request.*
import io.ktor.http.*
import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.model.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.io.files.Path
import kotlin.test.*
import kinuvo.server.ConnectionSecurity
import kinuvo.server.DeviceAuth
import kinuvo.server.NetworkSecurity
import kinuvo.server.ServerRuntime
import kinuvo.server.execution.RoomExecutionRecoveryStore
import kinuvo.server.execution.RoomInboxJournal

private class ServerSecurityTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ServerSecurityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServerSecurityTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("rotation does not expose an invalid credential to concurrent validation") {
            with(it) {
                val home = temporaryDirectories.create("rotation-security")
                val auth = DeviceAuth { testNow() }
                val jvmHarness = JvmAgentRuntime(Path(home.toString()))
                val database = requireNotNull(jvmHarness.database)
                auth.load(database)
                val token = assertNotNull(auth.authenticate("owner", null, auth.currentPairingCode()))
                val invalidated = CompletableDeferred<String>()
                val release = java.util.concurrent.CountDownLatch(1)
                val peers = object : PeerRegistry by auth {
                    override suspend fun rotate(token: String) = auth.rotate(token).also {
                        invalidated.complete(it)
                        check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }
                val runtime = ServerRuntime(jvmHarness, peers, serverRoutes(), security = ConnectionSecurity(validationIntervalMillis = 1),
                    executionStorage = RoomExecutionRecoveryStore(database), inboxJournal = RoomInboxJournal(database))
                runtime.start()
                val client = KinuvoClient("local:rotation", "owner", token = token,
                    transport = DirectTransport(runtime.operations, token, backgroundScoped = true))
                try {
                    client.connect()
                    val rotated = async { client.rotateToken() }
                    val replacement = withTimeout(5_000) { invalidated.await() }
                    delay(100)
                    assertIs<kinuvo.client.ConnectionState.Connected>(client.state.value)
                    release.countDown()
                    withTimeout(5_000) { rotated.await() }
                    assertEquals(replacement, client.token)
                    assertFalse(auth.valid(token))
                    assertTrue(client.call(AgentOperations.List, Unit).isNotEmpty())
                } finally { release.countDown(); client.dispose(); runtime.close() }
            }
        }

        test("the retired socket route returns 404 without upgrading") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(Path(temporaryDirectories.create("http-only").toString())))
                val port = server.start("127.0.0.1", 0, schedule = false)
                try {
                    withContext(Dispatchers.IO) {
                        Socket("127.0.0.1", port).use { socket ->
                            socket.soTimeout = 5_000
                            socket.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                                "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n" +
                                "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").toByteArray())
                            val reader = socket.getInputStream().bufferedReader()
                            assertEquals("HTTP/1.1 404 Not Found", reader.readLine())
                            val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                            assertTrue(headers.none { it.startsWith("Upgrade:", ignoreCase = true) })
                        }
                    }
                } finally { server.stop() }
            }
        }

        test("public hosting requires loopback and a fixed available port") {
            with(it) {
                fun server() = JvmServerHost(JvmAgentRuntime(Path(temporaryDirectories.create("public-security").toString())), network = NetworkSecurity("https://kinuvo.example.com"))
                for ((host, port) in listOf("0.0.0.0" to 8787, "127.0.0.1" to 0)) {
                    val server = server()
                    try { assertFailsWith<IllegalArgumentException> { server.start(host, port, schedule = false) } }
                    finally { server.stop() }
                }
                java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { occupied ->
                    val server = server()
                    try { assertFails { server.start("127.0.0.1", occupied.localPort, schedule = false) } }
                    finally { server.stop() }
                }
                Unit
            }
        }

        test("behind proxy mode allows a non loopback bind with a public url on a fixed port") {
            with(it) {
                fun server() = JvmServerHost(JvmAgentRuntime(Path(temporaryDirectories.create("proxy-security").toString())), network = NetworkSecurity("https://kinuvo.example.com", behindProxy = true))
                val free = java.net.ServerSocket(0).use { it.localPort }
                val bad = server()
                try { assertFailsWith<IllegalArgumentException> { bad.start("0.0.0.0", 0, schedule = false) } } finally { bad.stop() }
                val proxied = server()
                try {
                    assertEquals(free, proxied.start("0.0.0.0", free, schedule = false))
                    assertEquals("https://kinuvo.example.com", proxied.auth.pairing(false, false)?.publicUrl)
                    assertTrue(proxied.auth.pairing(false, false)?.addresses.orEmpty().isEmpty())
                } finally { proxied.stop() }
            }
        }

        test("ordinary devices cannot manage pairing configuration or approvals") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(Path(temporaryDirectories.create("server-security").toString())))
                val port = server.start("127.0.0.1", 0, schedule = false)
                val owner = KinuvoClient("http://127.0.0.1:$port", "owner", token = server.auth.sessionToken())
                var ordinary: KinuvoClient? = null
                try {
                    owner.connect()
                    val code = owner.call(DeviceOperations.Pairing, PairingParams())
                    ordinary = KinuvoClient("http://127.0.0.1:$port", "ordinary", pairingCode = code.code)
                    assertFalse(ordinary.connect().management)
                    assertTrue(ordinary.call(AgentOperations.List, Unit).isNotEmpty())
                    assertFails { ordinary.call(DeviceOperations.Pairing, PairingParams(management = true)) }
                    assertFails { ordinary.call(SessionOperations.Respond, RespondParams(SessionId("missing"), InteractionId("missing"), InteractionAnswer.Approval(ApprovalDecision.AllowOnce))) }
                    assertFails { ordinary.call(ProviderOperations.Login, ProviderRef("codex")) }
                    assertFails { ordinary.call(ProviderOperations.SignIn, ProviderSignInParams("codex", "http://127.0.0.1:1455/auth/callback")) }
                    assertFails { ordinary.call(ProviderOperations.SignInCancel, ProviderRef("codex")) }
                    assertFails { ordinary.call(ProviderOperations.SignInComplete, ProviderSignInCompleteParams("codex", "http://127.0.0.1:1455/auth/callback?state=x&code=x")) }
                    ordinary.rotateToken()
                    val current = ordinary.call(DeviceOperations.Paired, Unit).single { it.current }
                    ordinary.call(DeviceOperations.Revoke, DeviceRef(current.id))
                } finally { ordinary?.close(); owner.close(); server.stop() }
            }
        }

        test("ordinary devices answer questions but never decide approvals") {
            with(it) {
                val harness = JvmAgentRuntime(Path(temporaryDirectories.create("approval-security").toString()))
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0, schedule = false)
                val owner = KinuvoClient("http://127.0.0.1:$port", "owner", token = server.auth.sessionToken())
                var ordinary: KinuvoClient? = null
                try {
                    owner.connect()
                    ordinary = KinuvoClient("http://127.0.0.1:$port", "ordinary", pairingCode = owner.call(DeviceOperations.Pairing, PairingParams()).code)
                    assertFalse(ordinary.connect().management)
                    val agent = harness.store.agents().first()
                    val session = harness.newSession(agent).id
                    val approval = harness.approvals.register()
                    harness.log.publish(agent.id, session, AgentEvent.InteractionRequested(PendingInteraction.Approval(approval.id, ToolCallId("call"), "shell", "{}")))
                    val harnessAnswer = InteractionAnswer.Harness(kotlinx.serialization.json.JsonObject(mapOf("optionId" to kotlinx.serialization.json.JsonPrimitive("allow_once"))))
                    assertFails { ordinary.call(SessionOperations.Respond, RespondParams(session, approval.id, harnessAnswer)) }
                    assertFails { ordinary.call(SessionOperations.Respond, RespondParams(session, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))) }
                    assertTrue(owner.call(SessionOperations.Respond, RespondParams(session, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                    approval.close()

                    val form = harness.questions.register()
                    harness.log.publish(agent.id, session, AgentEvent.InteractionRequested(PendingInteraction.Questions(form.id, ToolCallId("ask"), "Which?", emptyList())))
                    assertTrue(ordinary.call(SessionOperations.Respond, RespondParams(session, form.id, InteractionAnswer.Questions(null))))
                    form.close()
                } finally { ordinary?.close(); owner.close(); server.stop() }
            }
        }

    }
}
