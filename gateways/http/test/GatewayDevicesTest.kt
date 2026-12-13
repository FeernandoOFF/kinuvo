// Real loopback sockets: Ktor's test engine hands a response to its client only once it completes, so it can't carry a live SSE stream.
@file:RealTime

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

private val Default = AgentId("default")

/** One SSE event as a client read it. */
private class Received(val event: String, val data: String, val id: String?)

/** One raw connection to `GET /events` asking for [events], resuming from [last] when set; what it reads lands in [received]. */
private class RawStream(scope: CoroutineScope, http: HttpClient, url: String, token: String, events: List<String>, last: String? = null) {
    val received = Channel<Received>(Channel.UNLIMITED)
    val job = scope.launch {
        try {
            http.sse("$url/events", request = {
                bearerAuth(token)
                last?.let { header(HttpHeaders.LastEventID, it) }
                parameter(StreamEvents.EventsParameter, ProtocolJson.encodeToString(ListSerializer(String.serializer()), events))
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

private class Gateway(val http: HttpClient, val server: TestServer, val scope: CoroutineScope, val gateway: HttpGateway, val url: String) {
    fun transport(token: String) = HttpTransport(url, token, http)
    fun stream(token: String, vararg events: String, last: String? = null) = RawStream(scope, http, url, token, events.toList(), last)
    suspend fun paired(token: String) = transport(token).call(DeviceOperations.Paired, Unit)
}

private suspend fun assertCode(code: String, block: suspend () -> Unit) =
    assertEquals(code, assertFailsWith<KinuvoException> { block() }.code)

private suspend fun <T> within(block: suspend () -> T): T = withTimeout(10.seconds) { block() }

private suspend fun gateway(limits: StreamLimits = StreamLimits(), block: suspend Gateway.() -> Unit) {
    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
    val http = HttpClient(ClientCIO) { install(SSE) }
    val server = TestServer.start()
    val gateway = HttpGateway(server.runtime.operations, scope, limits, clock = fixedSources().clock)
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

val GatewayDevicesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a gateway caller acts as the Device its token belongs to") {
        gateway {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val phoneId = server.auth.devices().single { it.name == "phone" }.id
            assertEquals(phoneId, paired(phone).single { it.current }.id)

            transport(phone).call(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Contacts)))
            assertEquals(setOf(DeviceToolKind.Contacts), server.auth.devices().single { it.id == phoneId }.tools)

            assertCode(WireErrorCode.InvalidParams) { transport(phone).call(DeviceOperations.Push, PushParams(PushSubscription("http://push.example", "k", "a"))) }
            val subscription = PushSubscription("https://push.example/phone", "k", "a")
            transport(phone).call(DeviceOperations.Push, PushParams(subscription))
            assertEquals(subscription, server.auth.devices().single { it.id == phoneId }.push)

            transport(phone).call(SurfaceOperations.Catalogs, SurfaceCatalogsParams(listOf(UiCatalog("phone-catalog"))))

            val managerId = server.auth.devices().single { it.name == "manager" }.id
            assertCode(WireErrorCode.Forbidden) { transport(phone).call(DeviceOperations.Revoke, DeviceRef(managerId)) }
            transport(manager).call(DeviceOperations.Revoke, DeviceRef(phoneId))
            assertTrue(server.auth.devices().none { it.id == phoneId })
            assertCode(WireErrorCode.Unauthenticated) { paired(phone) }
        }
    }

    test("rotating a token over HTTP answers the replacement and closes the old credential's stream") {
        gateway {
            server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val old = transport(phone)
            old.watch(SessionOperations.Sessions, SessionListParams(Default), SessionPage::apply)
            val stream = scope.async { old.connect() }
            within { old.stream.first { it != null } }
            val replacement = old.call(DeviceOperations.RotateToken, Unit)
            val end = within { stream.await() }
            assertIs<StreamEnd.Closed>(end)
            assertEquals(WireErrorCode.Unauthenticated, end.error.code)
            assertCode(WireErrorCode.Unauthenticated) { paired(phone) }
            assertTrue(paired(replacement).single { it.current }.name == "phone")
        }
    }

    test("presence: connected while a stream is attached, watching only in the foreground") {
        // A short heartbeat notices the dropped connection soon.
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val session = transport(manager).call(SessionOperations.Create, AgentRef(Default))
            val watcher = stream(manager, Api.DevicesChanged.name)
            watcher.opened()
            assertTrue(paired(manager).single { it.name == "phone" }.connected.not())

            transport(phone).call(DeviceOperations.Presence, PresenceParams(active = true, viewing = session.id))
            assertTrue(!server.harness.log.viewed(session.id), "a report without a stream isn't watching")

            val phoneStream = stream(phone)
            phoneStream.opened()
            watcher.event()
            assertTrue(paired(manager).single { it.name == "phone" }.connected)
            assertTrue(server.harness.log.viewed(session.id))

            transport(phone).call(DeviceOperations.Presence, PresenceParams(active = false, viewing = session.id))
            assertTrue(!server.harness.log.viewed(session.id), "a backgrounded app watches nothing")
            transport(phone).call(DeviceOperations.Presence, PresenceParams(active = true, viewing = session.id))
            assertTrue(server.harness.log.viewed(session.id))

            phoneStream.job.cancelAndJoin()
            watcher.event()
            assertTrue(!server.harness.log.viewed(session.id))
            assertTrue(paired(manager).single { it.name == "phone" }.connected.not())
        }
    }

    test("events arrive for the families a stream asked for, and only those") {
        gateway {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val events = stream(manager, Api.DevicesChanged.name)
            events.opened()
            transport(manager).call(SessionOperations.Create, AgentRef(Default))
            transport(phone).call(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Sleep)))
            // session.create broadcast session.changed first; the stream didn't ask for it.
            assertEquals(Api.DevicesChanged.name, events.event().name)
        }
    }

    test("a dropped connection replays the events it missed, and another set of families starts over") {
        gateway {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val first = stream(manager, Api.DevicesChanged.name)
            val opened = first.opened()
            first.job.cancelAndJoin()
            transport(phone).call(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Sleep)))
            within { gateway.streams[opened.stream]!!.sequence.first { it >= 1 } }

            val resumed = stream(manager, Api.DevicesChanged.name, last = "${opened.stream}:0")
            assertEquals(opened.copy(resumed = true), resumed.opened())
            val replayed = resumed.next(StreamEvents.Event)
            assertEquals("${opened.stream}:1", replayed.id)
            resumed.job.cancelAndJoin()

            val other = stream(manager, Api.DevicesChanged.name, Api.AgentsChanged.name, last = "${opened.stream}:1")
            val reopened = other.opened()
            assertTrue(!reopened.resumed && reopened.stream != opened.stream)
        }
    }

    test("a connection further behind than the buffer starts a new stream") {
        gateway(StreamLimits(buffer = 2)) {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val first = stream(manager, Api.DevicesChanged.name)
            val opened = first.opened()
            first.job.cancelAndJoin()
            listOf(DeviceToolKind.Sleep, DeviceToolKind.Contacts, DeviceToolKind.Workouts).forEach {
                transport(phone).call(DeviceOperations.Tools, DeviceToolsParams(setOf(it)))
            }
            within { gateway.streams[opened.stream]!!.sequence.first { it >= 3 } }
            val reopened = stream(manager, Api.DevicesChanged.name, last = "${opened.stream}:0").opened()
            assertTrue(!reopened.resumed && reopened.stream != opened.stream)
        }
    }

    test("an invalid events parameter is refused") {
        gateway {
            val manager = server.pairDevice("manager")
            val refused = assertFailsWith<SSEClientException> {
                http.sse("$url/events", request = { bearerAuth(manager); parameter(StreamEvents.EventsParameter, "{") }) { incoming.collect {} }
            }
            assertEquals(HttpStatusCode.BadRequest, refused.response?.status)
        }
    }
}
