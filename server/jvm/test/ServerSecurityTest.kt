package kinuvo.server.jvm

import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.testing.testNow

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.rpc.serverRoutes
import kinuvo.server.devices.*
import kinuvo.protocol.runtime.BrowserAuth
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.websocket.Frame as WsFrame
import io.ktor.websocket.readText
import io.ktor.websocket.close
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.model.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.io.files.Path
import kotlin.test.*
import kinuvo.server.ConnectionSecurity
import kinuvo.server.DeviceAuth
import kinuvo.server.NetworkSecurity
import kinuvo.server.ServerRuntime
import kinuvo.server.execution.RoomExecutionRecoveryStore
import kinuvo.server.execution.RoomInboxJournal

private suspend fun DefaultClientWebSocketSession.sendUnlessClosed(frame: WsFrame) {
    try { send(frame) } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
}

private suspend fun DefaultClientWebSocketSession.awaitClosed() = withTimeout(5_000) {
    try { closeReason.await() } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
}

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
                val requests = Channel<Frame>(Channel.UNLIMITED)
                val responses = Channel<Frame>(Channel.UNLIMITED)
                val serverConnection = object : FrameConnection {
                    override val incoming = requests.receiveAsFlow()
                    override suspend fun send(frame: Frame) { responses.send(frame) }
                    override suspend fun close() { requests.close(); responses.close() }
                }
                val clientConnection = object : FrameConnection {
                    override val incoming = responses.receiveAsFlow()
                    override suspend fun send(frame: Frame) { requests.send(frame) }
                    override suspend fun close() { requests.close(); responses.close() }
                }
                val serving = launch(Dispatchers.Default) { runtime.serve(serverConnection) }
                val client = KinuvoClient("local:rotation", "owner", token = token, connection = { clientConnection })
                try {
                    client.connect()
                    val rotated = async { client.rotateToken() }
                    val replacement = withTimeout(5_000) { invalidated.await() }
                    delay(100)
                    assertIs<kinuvo.client.ConnectionState.Connected>(client.state.value)
                    release.countDown()
                    withTimeout(5_000) { rotated.await() }
                    assertEquals(replacement, client.lastConnect?.token)
                    assertFalse(auth.valid(token))
                    assertTrue(client.call(AgentOperations.List, Unit).isNotEmpty())
                } finally { release.countDown(); client.close(); serving.cancelAndJoin(); runtime.close() }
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
                val owner = KinuvoClient("ws://127.0.0.1:$port/ws", "owner", token = server.auth.sessionToken())
                var ordinary: KinuvoClient? = null
                try {
                    owner.connect()
                    val code = owner.call(DeviceOperations.Pairing, PairingParams())
                    ordinary = KinuvoClient("ws://127.0.0.1:$port/ws", "ordinary", pairingCode = code.code)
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
                val owner = KinuvoClient("ws://127.0.0.1:$port/ws", "owner", token = server.auth.sessionToken())
                var ordinary: KinuvoClient? = null
                try {
                    owner.connect()
                    ordinary = KinuvoClient("ws://127.0.0.1:$port/ws", "ordinary", pairingCode = owner.call(DeviceOperations.Pairing, PairingParams()).code)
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

        test("unauthenticated connections time out and authentication failures close") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(Path(temporaryDirectories.create("ws-security").toString())), security = ConnectionSecurity(authenticationTimeoutMillis = 200))
                val port = server.start("127.0.0.1", 0, schedule = false)
                val http = HttpClient { install(WebSockets) }
                try {
                    val idle = http.webSocketSession("ws://127.0.0.1:$port/ws")
                    idle.awaitClosed()
                    val rejected = http.webSocketSession("ws://127.0.0.1:$port/ws")
                    rejected.send(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request("auth", Api.Connect.name,
                        ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("attacker", pairingCode = "wrong"))))))
                    val response = ProtocolJson.decodeFromString(Frame.serializer(), (rejected.incoming.receive() as WsFrame.Text).readText()) as Frame.Response
                    assertFalse(response.ok)
                    rejected.awaitClosed()
                    Unit
                } finally { http.close(); server.stop() }
            }
        }

        test("queued connect cannot retry after failure and oversized preauth frames close") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(Path(temporaryDirectories.create("preauth-security").toString())))
                val port = server.start("127.0.0.1", 0, schedule = false)
                val http = HttpClient { install(WebSockets) }
                try {
                    val code = server.auth.currentPairingCode()
                    val socket = http.webSocketSession("ws://127.0.0.1:$port/ws")
                    for ((id, secret) in listOf("bad" to "wrong", "retry" to code)) {
                        socket.sendUnlessClosed(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request(id, Api.Connect.name,
                            ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("attacker", pairingCode = secret))))))
                    }
                    socket.awaitClosed()
                    assertTrue(server.auth.devices().isEmpty())
                    assertEquals(code, server.auth.pairingCode)
                    val oversized = http.webSocketSession("ws://127.0.0.1:$port/ws")
                    oversized.send(WsFrame.Text("x".repeat(4097)))
                    oversized.awaitClosed()
                    assertTrue(server.auth.devices().isEmpty())
                    Unit
                } finally { http.close(); server.stop() }
            }
        }

        test("authenticated message flood closes the socket") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(Path(temporaryDirectories.create("message-security").toString())), security = ConnectionSecurity(messagesPerMinute = 2))
                val port = server.start("127.0.0.1", 0, schedule = false)
                val http = HttpClient { install(WebSockets) }
                try {
                    val socket = http.webSocketSession("ws://127.0.0.1:$port/ws")
                    socket.send(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request("auth", Api.Connect.name,
                        ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("owner", token = server.auth.sessionToken()))))))
                    assertTrue((ProtocolJson.decodeFromString(Frame.serializer(), (socket.incoming.receive() as WsFrame.Text).readText()) as Frame.Response).ok)
                    socket.send(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request("one", AgentOperations.List.name))))
                    socket.incoming.receive()
                    socket.send(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request("two", AgentOperations.List.name))))
                    socket.awaitClosed()
                    Unit
                } finally { http.close(); server.stop() }
            }
        }

        test("browser credentials persist rotate and stay in secure cookies") {
            with(it) {
                val home = temporaryDirectories.create("browser-security")
                fun newServer() = JvmServerHost(JvmAgentRuntime(Path(home.toString())), network = NetworkSecurity("https://kinuvo.example.com"))
                var server = newServer()
                val available = java.net.ServerSocket(0).use { it.localPort }
                val port = server.start("127.0.0.1", available, schedule = false)
                val http = HttpClient { install(WebSockets) }
                suspend fun browserSocket(cookie: String) = http.webSocketSession("ws://127.0.0.1:$port/ws") {
                    header("Origin", "https://kinuvo.example.com"); header("X-Forwarded-Proto", "https")
                        header("X-Forwarded-Host", "kinuvo.example.com"); header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                    header(HttpHeaders.Cookie, cookie.substringBefore(';'))
                }.also { socket ->
                    socket.send(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request("auth", Api.Connect.name,
                        ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), ConnectParams("browser"))))))
                    val response = ProtocolJson.decodeFromString(Frame.serializer(), (socket.incoming.receive() as WsFrame.Text).readText()) as Frame.Response
                    assertTrue(response.ok)
                    assertEquals("browser-session", ProtocolJson.decodeFromJsonElement(ConnectResult.serializer(), response.payload).token)
                }
                try {
                    val code = server.auth.currentPairingCode()
                    val forbidden = http.post("http://127.0.0.1:$port/auth/session") {
                        header("Origin", "https://evil.test"); header("X-Forwarded-Proto", "https")
                        setBody(ProtocolJson.encodeToString(ConnectParams.serializer(), ConnectParams("browser", pairingCode = code)))
                    }
                    assertEquals(HttpStatusCode.Forbidden, forbidden.status)
                    assertEquals(code, server.auth.pairingCode)
                    val incompatible = http.post("http://127.0.0.1:$port/auth/session") {
                        header("Origin", "https://kinuvo.example.com"); header("X-Forwarded-Proto", "https")
                        header("X-Forwarded-Host", "kinuvo.example.com"); header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                        header(HttpHeaders.ContentType, "application/json")
                        setBody("""{"device":"legacy","pairingCode":"$code"}""")
                    }
                    assertEquals(HttpStatusCode.Conflict, incompatible.status)
                    assertEquals(ProtocolRange(ProtocolVersion.Minimum, ProtocolVersion.Current), ProtocolJson.decodeFromString(ProtocolRange.serializer(), incompatible.bodyAsText()))
                    assertNull(incompatible.headers[HttpHeaders.SetCookie])
                    assertEquals(code, server.auth.pairingCode)
                    val accepted = http.post("http://127.0.0.1:$port/auth/session") {
                        header("Origin", "https://kinuvo.example.com"); header("X-Forwarded-Proto", "https")
                        header("X-Forwarded-Host", "kinuvo.example.com"); header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                        header(HttpHeaders.ContentType, "application/json")
                        setBody(ProtocolJson.encodeToString(ConnectParams.serializer(), ConnectParams("browser", pairingCode = code)))
                    }
                    assertEquals(HttpStatusCode.NoContent, accepted.status)
                    assertEquals("", accepted.bodyAsText())
                    val cookie = assertNotNull(accepted.headers[HttpHeaders.SetCookie])
                    assertTrue(cookie.contains("HttpOnly", ignoreCase = true))
                    assertTrue(cookie.contains("Secure", ignoreCase = true))
                    assertTrue(cookie.contains("SameSite=Strict", ignoreCase = true))
                    assertTrue(cookie.contains("__Host-kinuvo-session="))
                    assertTrue(parseServerSetCookieHeader(cookie).maxAge in 7_775_990..7_776_000)
                    val token = cookie.substringBefore(';').substringAfter('=')
                    val id = server.auth.devices().single().id
                    val socket = browserSocket(cookie)
                    socket.send(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request("rotate", DeviceOperations.RotateToken.name))))
                    var denied: Frame
                    do { denied = ProtocolJson.decodeFromString(Frame.serializer(), (socket.incoming.receive() as WsFrame.Text).readText()) }
                    while (denied !is Frame.Response || denied.id != "rotate")
                    assertFalse(denied.ok)
                    assertTrue(server.auth.valid(token))
                    socket.close()

                    server.stop()
                    server = newServer()
                    server.start("127.0.0.1", port, schedule = false)
                    assertTrue(server.auth.valid(token))
                    val resumed = http.post("http://127.0.0.1:$port/auth/session") {
                        header("Origin", "https://kinuvo.example.com"); header("X-Forwarded-Proto", "https")
                        header("X-Forwarded-Host", "kinuvo.example.com"); header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                        header(HttpHeaders.Cookie, cookie.substringBefore(';'))
                        setBody(ProtocolJson.encodeToString(ConnectParams.serializer(), ConnectParams("browser")))
                    }
                    assertEquals(HttpStatusCode.NoContent, resumed.status)
                    assertNull(resumed.headers[HttpHeaders.SetCookie], "Reloading must not extend expiry")
                    val other = browserSocket(cookie)
                    val foreignRotation = http.post("http://127.0.0.1:$port/auth/rotate") {
                        header("Origin", "https://evil.test"); header("X-Forwarded-Proto", "https")
                        header(HttpHeaders.Cookie, cookie.substringBefore(';'))
                        setBody(ProtocolJson.encodeToString(ConnectParams.serializer(), ConnectParams("browser")))
                    }
                    assertEquals(HttpStatusCode.Forbidden, foreignRotation.status)
                    assertTrue(server.auth.valid(token))
                    val rotated = http.post("http://127.0.0.1:$port/auth/rotate") {
                        header("Origin", "https://kinuvo.example.com"); header("X-Forwarded-Proto", "https")
                        header("X-Forwarded-Host", "kinuvo.example.com"); header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                        header(HttpHeaders.Cookie, cookie.substringBefore(';'))
                        setBody(ProtocolJson.encodeToString(ConnectParams.serializer(), ConnectParams("browser")))
                    }
                    assertEquals(HttpStatusCode.NoContent, rotated.status)
                    assertEquals("", rotated.bodyAsText())
                    val replacementCookie = assertNotNull(rotated.headers[HttpHeaders.SetCookie])
                    assertTrue(parseServerSetCookieHeader(replacementCookie).maxAge in 7_775_990..7_776_000)
                    val replacement = replacementCookie.substringBefore(';').substringAfter('=')
                    assertFalse(server.auth.valid(token))
                    assertTrue(server.auth.valid(replacement))
                    assertEquals(id, server.auth.devices().single().id)
                    other.awaitClosed()
                    val reconnected = browserSocket(replacementCookie)
                    val replay = http.post("http://127.0.0.1:$port/auth/session") {
                        header("Origin", "https://kinuvo.example.com"); header("X-Forwarded-Proto", "https")
                        header("X-Forwarded-Host", "kinuvo.example.com"); header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
                        header(HttpHeaders.Cookie, cookie.substringBefore(';'))
                        setBody(ProtocolJson.encodeToString(ConnectParams.serializer(), ConnectParams("browser")))
                    }
                    assertEquals(HttpStatusCode.Unauthorized, replay.status)
                    server.auth.revoke(id)
                    assertFalse(server.auth.valid(replacement))
                    reconnected.sendUnlessClosed(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), Frame.Request("revoked", AgentOperations.List.name))))
                    reconnected.awaitClosed()
                    Unit
                } finally { http.close(); server.stop() }
            }
        }
    }
}
