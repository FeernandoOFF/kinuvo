// Real loopback sockets: Ktor's test engine hands a response to its client only once it completes, so it can't carry a live SSE stream.
@file:RealTime

package kinuvo.gateways.http

import kinuvo.testing.fixedSources
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import kinuvo.testing.RealTime
import kinuvo.client.HttpTransport
import kinuvo.client.KinuvoException
import kinuvo.client.StreamEnd
import kinuvo.client.WatchedView
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.UpdateSessionParams
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.server.TestServer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path


/** The gateway mounted in a test application over a real in-process Server; [gateway] can be swapped, as a restart does. */
private class Harness(val http: HttpClient, var server: TestServer, val scope: CoroutineScope, var gateway: HttpGateway) {
    lateinit var url: String

    fun transport(token: String) = HttpTransport(url, token, http)

    /** Runs [transport]'s stream until it ends, in the background. */
    fun stream(transport: HttpTransport) = scope.async { transport.connect() }

    suspend fun created(transport: HttpTransport): SessionInfo = transport.call(SessionOperations.Create, AgentRef(Default))

    /** Waits until the gateway buffered [count] events on [transport]'s current stream. */
    suspend fun buffered(transport: HttpTransport, count: Long) = within {
        gateway.streams[transport.stream.first { it != null }!!.stream]!!.sequence.first { it >= count }
    }
}


private suspend fun WatchedView<SessionPage>.holds(vararg sessions: SessionInfo) = within {
    state.first { page -> page != null && sessions.all { s -> page.sessions.any { it.id == s.id } } }
}

private suspend fun gatewayTest(limits: StreamLimits = StreamLimits(), home: Path? = null, runtime: (OperationRuntime) -> OperationRuntime = { it }, block: suspend Harness.() -> Unit) {
    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
    val http = HttpClient(ClientCIO)
    val server = TestServer.start(home = home)
    val harness = Harness(http, server, scope, HttpGateway(runtime(server.runtime.operations), scope, limits, clock = fixedSources().clock))
    val listener = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { httpGateway { harness.gateway } } }.startSuspend()
    try {
        harness.url = "http://127.0.0.1:${listener.engine.resolvedConnectors().first().port}"
        harness.block()
    } finally {
        http.close()
        scope.cancel()
        listener.stopSuspend(0, 0)
        harness.server.stop()
    }
}

/** A Server whose first opening of a view sends a delta off its revision. */
private class GappedRuntime(private val session: SessionInfo) : OperationRuntime {
    private var openings = 0
    val detached = CompletableDeferred<Unit>()
    override suspend fun attach(credential: Credential, stream: String) = Attachment { detached.complete(Unit) }
    override val epoch = "e1"
    override val catalog get() = Catalog.descriptors
    override suspend fun capabilities(credential: Credential) = setOf(Capability.Device)
    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential) = Outcome.Failed(WireError(WireErrorCode.NotFound, operation))
    override suspend fun awaitInvalid(credential: Credential) = awaitCancellation()
    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> {
        val first = openings++ == 0
        return Outcome.Ok(flow {
            emit(ViewUpdate.Snapshot(0, ProtocolJson.encodeToJsonElement(SessionPage.serializer(), SessionPage(emptyList(), hasMore = false))))
            if (first) emit(ViewUpdate.Delta(base = 5, revision = 6, ProtocolJson.encodeToJsonElement(SessionInfo.serializer(), session)))
            awaitCancellation()
        })
    }
}

val HttpGatewayTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a delta off its view's revision starts a new stream that resets the view") {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        val runtime = GappedRuntime(SessionInfo(SessionId("s1"), Default, "Lost"))
        val gateway = HttpGateway(runtime, scope, StreamLimits(heartbeat = 100.milliseconds), clock = fixedSources().clock)
        val listener = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { httpGateway { gateway } } }.startSuspend()
        val http = HttpClient(ClientCIO)
        try {
            val transport = HttpTransport("http://127.0.0.1:${listener.engine.resolvedConnectors().first().port}", "token", http)
            val sessions = transport.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
            assertEquals(StreamEnd.Gap, within { transport.connect() })
            val gapped = transport.stream.value!!
            within { runtime.detached.await() }
            val stream = scope.async { transport.connect() }
            within { sessions.resets.first { it == 1 } }
            val reopened = transport.stream.value!!
            assertTrue(reopened.stream != gapped.stream && !reopened.resumed)
            assertEquals(emptyList(), sessions.state.value?.sessions)
            stream.cancelAndJoin()
        } finally {
            http.close()
            scope.cancel()
            listener.stopSuspend(0, 0)
        }
    }


    test("a command answers with its result, and declared errors map to statuses") {
        gatewayTest {
            val management = server.pairDevice("manager")
            val created = transport(management).call(SessionOperations.Create, AgentRef(Default))
            assertEquals(Default, created.agentId)

            suspend fun post(name: String, token: String?, body: String): Pair<HttpStatusCode, String> =
                http.post("$url/operations/$name") { token?.let(::bearerAuth); setBody(body) }.let { it.status to it.bodyAsText() }

            val (missing, error) = post("session.create", management, """{"agentId":"missing"}""")
            assertEquals(HttpStatusCode.NotFound, missing)
            assertEquals(WireErrorCode.NotFound, ProtocolJson.decodeFromString(WireError.serializer(), error).code)
            assertFailsWith<KinuvoException.NotFound> { transport(management).call(SessionOperations.Create, AgentRef(AgentId("missing"))) }
            assertEquals(HttpStatusCode.BadRequest, post("session.create", management, "not json").first)
            assertEquals(HttpStatusCode.Unauthorized, post("session.create", null, """{"agentId":"default"}""").first)
            assertEquals(HttpStatusCode.Unauthorized, post("session.create", "unknown", """{"agentId":"default"}""").first)
        }
    }

    test("a caller without the declared capability is refused") {
        gatewayTest {
            val management = server.pairDevice("manager")
            val device = server.pairDevice("phone")
            val session = created(transport(management))
            val refused = http.post("$url/operations/session.configure") { bearerAuth(device); setBody("""{"agentId":"default","sessionId":"${session.id.value}","settings":{}}""") }
            assertEquals(HttpStatusCode.Forbidden, refused.status)
            assertEquals(WireErrorCode.Forbidden, ProtocolJson.decodeFromString(WireError.serializer(), refused.bodyAsText()).code)
        }
    }

    test("a view sends a snapshot, then deltas on its revisions") {
        gatewayTest {
            val transport = transport(server.pairDevice())
            val first = created(transport)
            val sessions = transport.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
            val stream = stream(transport)
            sessions.holds(first)
            val second = created(transport)
            val third = created(transport)
            sessions.holds(first, second, third)
            assertEquals(0, sessions.resets.value)
            assertEquals(false, transport.stream.value?.resumed)
            stream.cancelAndJoin()
        }
    }

    test("deltas keep favorites and aggregates, and remove a Session that leaves the chats") {
        gatewayTest {
            val transport = transport(server.pairDevice())
            val kept = created(transport)
            val leaving = created(transport)
            val sessions = transport.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
            val stream = stream(transport)
            sessions.holds(kept, leaving)
            transport.call(SessionOperations.Update, UpdateSessionParams(Default, kept.id, favorite = true, settled = true))
            within { sessions.state.first { page -> page!!.favorites.any { it.id == kept.id } } }
            server.harness.log.deleteSession(Default, leaving.id)
            within { sessions.state.first { page -> page!!.sessions.none { it.id == leaving.id } } }
            assertEquals(server.harness.log.page(Default, null, 30), sessions.state.value)
            assertEquals(0, sessions.resets.value)
            stream.cancelAndJoin()
        }
    }

    test("a dropped connection replays what it missed from Last-Event-ID") {
        gatewayTest {
            val transport = transport(server.pairDevice())
            val sessions = transport.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
            var stream = stream(transport)
            within { sessions.state.first { it != null } }
            val opened = transport.stream.value!!
            stream.cancelAndJoin()
            val missed = created(transport)
            buffered(transport, 2)
            stream = stream(transport)
            within { transport.stream.first { it != opened } }
            assertEquals(opened.copy(resumed = true), transport.stream.value)
            sessions.holds(missed)
            assertEquals(0, sessions.resets.value)
            stream.cancelAndJoin()
        }
    }

    test("a connection further behind than the buffer starts over with a reset") {
        val detached = CompletableDeferred<Unit>()
        gatewayTest(StreamLimits(buffer = 2, heartbeat = 100.milliseconds), runtime = { original ->
            object : OperationRuntime by original {
                override suspend fun attach(credential: Credential, stream: String): Attachment {
                    val attachment = original.attach(credential, stream)
                    return Attachment { attachment.detach(); detached.complete(Unit) }
                }
            }
        }) {
            val transport = transport(server.pairDevice())
            val sessions = transport.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
            var stream = stream(transport)
            within { sessions.state.first { it != null } }
            val opened = transport.stream.value!!
            stream.cancelAndJoin()
            within { detached.await() }
            // One at a time: changes that arrive while the view reads coalesce into one event.
            val missed = List(3) { index -> created(transport).also { buffered(transport, index + 2L) } }
            stream = stream(transport)
            within { transport.stream.first { it != opened } }
            val reopened = transport.stream.value!!
            assertEquals(false, reopened.resumed)
            assertTrue(reopened.stream != opened.stream)
            sessions.holds(*missed.toTypedArray())
            assertEquals(1, sessions.resets.value)
            stream.cancelAndJoin()
        }
    }

    test("a Server restart changes the epoch and resets the views") {
        TemporaryDirectories().use { temporary ->
            val home = Path(temporary.create("kinuvo-gateway").toString())
            gatewayTest(home = home) {
                val transport = transport(server.pairDevice())
                val sessions = transport.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
                var stream = stream(transport)
                within { sessions.state.first { it != null } }
                val opened = transport.stream.value!!
                stream.cancelAndJoin()
                server.stop()
                server = TestServer.start(home = home)
                gateway = HttpGateway(server.runtime.operations, scope, clock = fixedSources().clock)
                val afterRestart = created(transport)
                stream = stream(transport)
                within { transport.stream.first { it != opened } }
                val reopened = transport.stream.value!!
                assertTrue(reopened.epoch != opened.epoch)
                assertEquals(false, reopened.resumed)
                sessions.holds(afterRestart)
                assertEquals(1, sessions.resets.value)
                stream.cancelAndJoin()
            }
        }
    }

    test("revoking the token closes its stream") {
        gatewayTest {
            server.pairDevice("manager")
            val transport = transport(server.pairDevice("phone"))
            val sessions = transport.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
            val stream = stream(transport)
            within { sessions.state.first { it != null } }
            server.auth.revoke(server.auth.devices().single { it.name == "phone" }.id)
            val end = within { stream.await() }
            assertIs<StreamEnd.Closed>(end)
            assertEquals(WireErrorCode.Unauthenticated, end.error.code)
            assertIs<StreamEnd.Closed>(transport.connect())
        }
    }
}

