// Real loopback sockets: Ktor's test engine hands a response to its client only once it completes, so it can't carry a live SSE stream.
@file:RealTime

package kinuvo.gateways.http

import kinuvo.protocol.agent.AgentOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.http.HttpStatusCode
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.get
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
import kinuvo.client.KinuvoClient
import kinuvo.client.StreamOpening
import kinuvo.client.StreamReset
import kinuvo.protocol.computer.ComputerScreen
import kinuvo.protocol.screen.ScreenControlRequest
import kinuvo.protocol.screen.ScreenFrame
import kinuvo.protocol.screen.ScreenFrameAck
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.screen.ScreenRef
import kinuvo.protocol.screen.ScreenSubscription
import kinuvo.protocol.screen.ScreenWatch
import kinuvo.protocol.computer.ComputerRequest
import kinuvo.protocol.computer.ComputerResult
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.client.KinuvoException
import kinuvo.client.StreamEnd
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


val GatewayDevicesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("intentional stream close authenticates ownership and releases resources immediately") {
        gateway(StreamLimits(heartbeat = 3600.seconds)) {
            val token = server.pairDevice("viewer")
            val other = server.pairDevice("other")
            val stream = stream(token)
            val id = stream.opened().stream
            assertEquals(HttpStatusCode.Unauthorized, http.post("$url/events/$id/close").status)
            assertEquals(HttpStatusCode.NotFound, http.post("$url/events/$id/close") { bearerAuth(other) }.status)
            assertTrue(gateway.streams[id] != null)
            assertEquals(HttpStatusCode.NoContent, within { http.post("$url/events/$id/close") { bearerAuth(token) } }.status)
            assertTrue(gateway.streams[id] == null)
            stream.job.cancelAndJoin()
        }
    }

    test("SDK instances elect one Device receiver and a background notification client leaves it elected") {
        gateway {
            server.pairDevice("manager")
            val token = server.pairDevice("computer")
            fun instance(name: String, register: Boolean = true): Pair<KinuvoClient, HttpTransport> {
                val transport = HttpTransport(url, token, http, backgroundScoped = !register, clock = fixedSources().clock)
                val client = KinuvoClient("$url", name, token = token, transport = transport, registerDeviceTools = register,
                    deviceTools = { setOf(DeviceToolKind.Computer) },
                    computer = { ComputerResult(DeviceToolStatus.Ready, message = name) })
                return client to transport
            }
            val (a, first) = instance("first")
            val (b, second) = instance("second")
            val (notifications, background) = instance("notifications", false)
            try {
                within { a.connect() }
                val computer = server.harness.computers.all().single()
                assertEquals("first", within { computer.perform(ComputerRequest()) }.message)
                within { b.connect() }
                assertEquals("second", within { computer.perform(ComputerRequest()) }.message)
                notifications.setActive(false)
                within { notifications.connect() }
                notifications.updateDeviceTools()
                assertEquals("second", within { computer.perform(ComputerRequest()) }.message)
                a.updateDeviceTools()
                assertEquals("first", within { computer.perform(ComputerRequest()) }.message)
            } finally {
                a.close(); b.close(); notifications.close()
                first.dispose(); second.dispose(); background.dispose()
            }
        }
    }

    test("background replacement releases all four retained watches and control before rebuilding") {
        gateway(StreamLimits(retention = 3600.seconds, heartbeat = 100.milliseconds)) {
            val token = server.pairDevice("viewer")
            val source = server.client("source", deviceTools = { setOf(DeviceToolKind.Computer) },
                computer = { ComputerResult(DeviceToolStatus.Ready, screen = ComputerScreen("capture", 10, 10, screenshot = "image")) })
            within { source.connect() }
            val ref = ScreenRef("computer", server.auth.devices().single { it.name == "source" }.id)
            val viewer = transport(token)
            val observer = stream(token, DeviceOperations.DevicesChanged.name)
            val independent = observer.opened().stream
            val openings = Channel<Pair<StreamOpening, List<ScreenSubscription>>>(Channel.UNLIMITED)
            val frames = Channel<ScreenFrame>(Channel.UNLIMITED)
            val owner = scope.launch {
                viewer.run(onOpened = { opening ->
                    val screen = viewer.call(ScreenOperations.List, null).single { it.ref == ref }
                    assertTrue(screen.control.holder == null || screen.control.suspended, "the abandoned stream released active control")
                    val watches = List(4) { viewer.call(ScreenOperations.Watch, ScreenWatch(ref, thumbnail = it > 0)) }
                    viewer.call(ScreenOperations.Control, ScreenControlRequest(ref, screen.control.generation, take = true))
                    openings.send(opening to watches)
                }, onEvent = { event ->
                    if (event.name == ScreenOperations.ScreenFrame.name) frames.send(ProtocolJson.decodeFromJsonElement(ScreenFrame.serializer(), event.payload))
                })
            }
            try {
                var (opening, watches) = within { openings.receive() }
                repeat(3) {
                    val delivered = List(4) { within { frames.receive() } }
                    assertEquals(watches.map { it.id }.toSet(), delivered.map { it.subscription }.toSet())
                    assertCode(WireErrorCode.Conflict) { viewer.call(ScreenOperations.Watch, ScreenWatch(ref)) }
                    val previous = opening.opened.stream
                    val stale = delivered.first()
                    viewer.setActive(false)
                    within { viewer.connectedStream.first { it == null } }
                    viewer.setActive(true)
                    val replacement = within { openings.receive() }
                    opening = replacement.first
                    watches = replacement.second
                    assertEquals(StreamReset.Background, opening.reason)
                    assertTrue(!opening.opened.resumed && opening.opened.stream != previous)
                    assertEquals(null, gateway.streams[previous], "the old stream was retired before the opening callback")
                    assertTrue(gateway.streams[independent] != null, "another SDK instance was preserved")
                    assertCode(WireErrorCode.NotFound) {
                        viewer.call(ScreenOperations.Ack, ScreenFrameAck(stale.subscription, stale.epoch, stale.sequence))
                    }
                }
            } finally { owner.cancelAndJoin(); viewer.dispose() }
        }
    }

    test("stream replacement only retires a detached stream owned by the same credential") {
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val a = server.pairDevice("a")
            val b = server.pairDevice("b")
            val original = stream(a)
            val old = original.opened().stream
            val foreign = RawStream(scope, http, url, b, emptyList(), replace = old)
            foreign.opened()
            assertTrue(gateway.streams[old] != null)
            assertEquals(null, presence(a, old, true, null), "the foreign replacement left the stream attached")
            val refused = http.get("$url/events") { bearerAuth(a); header(StreamEvents.ReplaceHeader, old) }
            assertEquals(HttpStatusCode.Conflict, refused.status)
            val invalidResume = http.get("$url/events") { bearerAuth(a); header(HttpHeaders.LastEventID, "$old:1") }
            assertEquals(HttpStatusCode.Conflict, invalidResume.status, "an invalid replay cursor cannot retire an attached stream either")
            assertEquals(null, presence(a, old, true, null), "another instance cannot replace an attached stream")
            assertTrue(original.job.isActive)
            val watcher = stream(b, DeviceOperations.DevicesChanged.name)
            watcher.opened()
            original.job.cancelAndJoin()
            until(watcher) { !paired(b).single { it.name == "a" }.connected }
            val replacement = RawStream(scope, http, url, a, emptyList(), replace = old)
            assertTrue(replacement.opened().stream != old)
            assertEquals(null, gateway.streams[old])
            assertEquals(WireErrorCode.InvalidParams, presence(a, old, true, null)?.code)
        }
    }

    test("a gateway caller acts as the Device its token belongs to") {
        gateway {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val phoneId = server.auth.devices().single { it.name == "phone" }.id
            assertEquals(phoneId, paired(phone).single { it.current }.id)

            transport(phone).call(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Contacts)))
            assertEquals(setOf(DeviceToolKind.Contacts), server.auth.devices().single { it.id == phoneId }.tools)

            assertCode(WireErrorCode.InvalidParams) { transport(phone).call(DeviceOperations.Push, PushParams(PushSubscription("http://push.example", "k", "a", urgent = true, activity = true))) }
            val subscription = PushSubscription("https://push.example/phone", "k", "a", urgent = true, activity = true)
            transport(phone).call(DeviceOperations.Push, PushParams(subscription))
            assertEquals(subscription, server.auth.devices().single { it.id == phoneId }.push)

            assertCode(WireErrorCode.InvalidParams, "Surface catalogs belong to a connected stream") {
                transport(phone).call(SurfaceOperations.Catalogs, SurfaceCatalogsParams(listOf(UiCatalog("phone-catalog"))))
            }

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

    test("presence is per stream: a Device watches while any of its streams watches in the foreground") {
        // A short heartbeat notices a dropped connection soon.
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val session = transport(manager).call(SessionOperations.Create, AgentRef(Default)).id
            val watcher = stream(manager, DeviceOperations.DevicesChanged.name)
            watcher.opened()
            suspend fun phoneConnected() = paired(manager).single { it.name == "phone" }.connected
            suspend fun viewed() = server.harness.log.viewed(session)
            assertTrue(!phoneConnected())
            assertEquals(WireErrorCode.InvalidParams, presence(phone, null, true, session)?.code, "a report names its stream")

            val a = stream(phone)
            val aId = a.opened().stream
            val b = stream(phone)
            val bId = b.opened().stream
            assertTrue(phoneConnected(), "a stream connects before its opening is written")
            assertEquals(null, presence(phone, aId, true, session))
            assertEquals(null, presence(phone, bId, false, null))
            assertTrue(viewed(), "a backgrounded stream doesn't override a watching one")
            assertEquals(null, presence(phone, aId, false, session))
            assertTrue(!viewed(), "a backgrounded app watches nothing")
            assertEquals(null, presence(phone, aId, true, session))
            assertTrue(viewed())

            a.job.cancelAndJoin()
            until(watcher) { !viewed() }
            assertTrue(phoneConnected(), "stream b keeps the Device connected")
            b.job.cancelAndJoin()
            until(watcher) { !phoneConnected() }
        }
    }

    test("Surface catalogs follow their stream and go when the Device is revoked") {
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val watcher = stream(manager, DeviceOperations.DevicesChanged.name)
            watcher.opened()
            val phoneStream = stream(phone)
            val id = phoneStream.opened().stream
            val catalogs = listOf(UiCatalog("phone-catalog"))
            assertEquals(null, post(SurfaceOperations.Catalogs, SurfaceCatalogsParams(catalogs), phone, id))
            assertEquals(catalogs, server.harness.uiCatalogs.forRun())
            transport(manager).call(DeviceOperations.Revoke, DeviceRef(server.auth.devices().single { it.name == "phone" }.id))
            until(watcher) { server.harness.uiCatalogs.forRun().isEmpty() }
            assertTrue(!paired(manager).any { it.name == "phone" })
        }
    }

    test("events arrive for the families a stream asked for, and only those") {
        gateway {
            val manager = server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val events = stream(manager, SessionOperations.SessionChanged.name)
            events.opened()
            transport(phone).call(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Sleep)))
            transport(manager).call(SessionOperations.Create, AgentRef(Default))
            // device.tools announced devices.changed first; the stream didn't ask for it.
            assertEquals(SessionOperations.SessionChanged.name, events.event().name)
        }
    }

    test("a dropped connection replays the events it missed, and another set of families starts over") {
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val manager = server.pairDevice("manager")
            val watcher = stream(server.pairDevice("observer"), DeviceOperations.DevicesChanged.name)
            watcher.opened()
            val first = stream(manager, SessionOperations.SessionChanged.name)
            val opened = first.opened()
            first.job.cancelAndJoin()
            until(watcher) { !paired(manager).single { it.current }.connected }
            transport(manager).call(SessionOperations.Create, AgentRef(Default))
            within { gateway.streams[opened.stream]!!.sequence.first { it >= 1 } }

            val resumed = stream(manager, SessionOperations.SessionChanged.name, last = "${opened.stream}:0")
            assertEquals(opened.copy(resumed = true), resumed.opened())
            val replayed = resumed.next(StreamEvents.Event)
            assertEquals("${opened.stream}:1", replayed.id)
            assertEquals(SessionOperations.SessionChanged.name, ProtocolJson.decodeFromString(ServerEvent.serializer(), replayed.data).name)
            resumed.job.cancelAndJoin()
            until(watcher) { !paired(manager).single { it.current }.connected }

            val other = stream(manager, SessionOperations.SessionChanged.name, AgentOperations.AgentsChanged.name, last = "${opened.stream}:1")
            val reopened = other.opened()
            assertTrue(!reopened.resumed && reopened.stream != opened.stream)
        }
    }

    test("a connection further behind than the buffer starts a new stream") {
        gateway(StreamLimits(buffer = 2, heartbeat = 100.milliseconds)) {
            val manager = server.pairDevice("manager")
            val watcher = stream(server.pairDevice("observer"), DeviceOperations.DevicesChanged.name)
            watcher.opened()
            val first = stream(manager, SessionOperations.SessionChanged.name)
            val opened = first.opened()
            first.job.cancelAndJoin()
            until(watcher) { !paired(manager).single { it.current }.connected }
            repeat(3) { transport(manager).call(SessionOperations.Create, AgentRef(Default)) }
            within { gateway.streams[opened.stream]!!.sequence.first { it >= 3 } }
            val reopened = stream(manager, SessionOperations.SessionChanged.name, last = "${opened.stream}:0").opened()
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
