package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.http.HttpStatusCode
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import kinuvo.client.HttpTransport
import kinuvo.client.KinuvoException
import kinuvo.client.StreamEnd
import kinuvo.protocol.Api
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireError
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.connection.PresenceParams
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.device.DeviceRef
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolsParams
import kinuvo.protocol.push.PushParams
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.surface.SurfaceCatalogsParams
import kinuvo.protocol.surface.SurfaceOperations
import kinuvo.protocol.surface.UiCatalog
import kinuvo.testing.RealTime
import kinuvo.testing.server.TestServer
import kinuvo.testing.fixedSources
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer


internal val Default = AgentId("default")

/** One SSE event as a client read it. */
internal class Received(val event: String, val data: String, val id: String?)

/** One raw connection to `GET /events` asking for [events], resuming from [last] when set; what it reads lands in [received]. */
internal class RawStream(scope: CoroutineScope, http: HttpClient, url: String, token: String, events: List<String>, last: String? = null, views: List<ViewRequest> = emptyList(), replace: String? = null) {
    val received = Channel<Received>(Channel.UNLIMITED)
    val job = scope.launch {
        try {
            http.sse("$url/events", request = {
                bearerAuth(token)
                last?.let { header(HttpHeaders.LastEventID, it) }
                replace?.let { header(StreamEvents.ReplaceHeader, it) }
                parameter(StreamEvents.EventsParameter, ProtocolJson.encodeToString(ListSerializer(String.serializer()), events))
                parameter(StreamEvents.ViewsParameter, ProtocolJson.encodeToString(ListSerializer(ViewRequest.serializer()), views))
            }) { incoming.collect { received.send(Received(it.event.orEmpty(), it.data.orEmpty(), it.id)) } }
        } finally { received.close() }
    }
    var lastId: String? = null
        private set

    /** The next event named [event], skipping others. */
    suspend fun next(event: String): Received = within {
        var next: Received
        do {
            next = received.receive()
            next.id?.let { lastId = it }
        } while (next.event != event)
        next
    }

    suspend fun opened() = ProtocolJson.decodeFromString(StreamOpened.serializer(), next(StreamEvents.Opened).data)

    suspend fun event(): ServerEvent = ProtocolJson.decodeFromString(ServerEvent.serializer(), next(StreamEvents.Event).data)
}

internal class Gateway(val http: HttpClient, val server: TestServer, val scope: CoroutineScope, val gateway: HttpGateway, val url: String) {
    fun transport(token: String) = HttpTransport(url, token, http)
    fun stream(token: String, vararg events: String, last: String? = null) = RawStream(scope, http, url, token, events.toList(), last)
    suspend fun paired(token: String) = transport(token).call(DeviceOperations.Paired, Unit)

    /** Posts [operation] for the SDK instance holding [stream]; the error it answered, or null. */
    suspend fun <P> post(operation: RequestType<P, *>, params: P, token: String, stream: String?): WireError? {
        val response = http.post("$url/operations/${operation.name}") {
            bearerAuth(token)
            stream?.let { header(StreamEvents.StreamHeader, it) }
            setBody(ProtocolJson.encodeToString(operation.params, params))
        }
        return if (response.status == HttpStatusCode.OK) null else ProtocolJson.decodeFromString(WireError.serializer(), response.bodyAsText())
    }

    suspend fun presence(token: String, stream: String?, active: Boolean, viewing: SessionId?) =
        post(DeviceOperations.Presence, PresenceParams(active, viewing), token, stream)

    /** Re-checks [holds] after each event [watcher] reads until it holds: a lifecycle change is followed by `devices.changed`. */
    suspend fun until(watcher: RawStream, holds: suspend () -> Boolean) = within { while (!holds()) watcher.event() }
}

internal suspend fun assertCode(code: String, message: String? = null, block: suspend () -> Unit) =
    assertEquals(code, assertFailsWith<KinuvoException> { block() }.code, message)

internal suspend fun <T> within(block: suspend () -> T): T = withTimeout(10.seconds) { block() }

internal suspend fun gateway(limits: StreamLimits = StreamLimits(), runtime: (OperationRuntime) -> OperationRuntime = { it }, start: suspend () -> TestServer = { TestServer.start() }, block: suspend Gateway.() -> Unit) {
    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
    val http = HttpClient(ClientCIO) { install(SSE) }
    val server = start()
    val gateway = HttpGateway(runtime(server.runtime.operations), scope, limits, clock = fixedSources().clock)
    val listener = embeddedServer(CIO, port = 0, host = "127.0.0.1") { routing { httpGateway { gateway } } }.startSuspend()
    try {
        Gateway(http, server, scope, gateway, "http://127.0.0.1:${listener.engine.resolvedConnectors().first().port}").block()
    } finally {
        http.close()
        scope.cancel()
        listener.stopSuspend(0, 0)
        server.stop()
    }
}

