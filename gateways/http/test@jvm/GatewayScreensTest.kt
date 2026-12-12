// Real loopback sockets: Ktor's test engine hands a response to its client only once it completes, so it can't carry a live SSE stream.
@file:RealTime

package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.get
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.plugin.PluginDefinition
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.screen.ScreenFrame
import kinuvo.protocol.screen.ScreenFrameAck
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.LiveCallRef
import kinuvo.protocol.voice.LivePeerParams
import kinuvo.protocol.voice.LivePeerState
import kinuvo.protocol.voice.VoiceOperations
import kinuvo.server.plugin.LiveCall
import kinuvo.server.plugin.LiveCallEvent
import kinuvo.server.plugin.LiveCallProvider
import kinuvo.server.plugin.LiveCallStart
import kinuvo.server.plugin.ReplyKind
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.VoiceContext
import kinuvo.testing.server.TestServer
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.computer.ComputerResult
import kinuvo.protocol.computer.ComputerScreen
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.protocol.device.DeviceToolsParams
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.screen.ScreenControlRequest
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.screen.ScreenRef
import kinuvo.protocol.screen.ScreenWatch
import kinuvo.testing.RealTime
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.cancelAndJoin
import kotlin.time.Duration.Companion.milliseconds

private class RetainedCall : ServerPlugin, LiveCallProvider, LiveCall {
    override val definition = PluginDefinition("test.live-call", "Live call")
    override val liveCalls get() = this
    val events = Channel<LiveCallEvent>(Channel.UNLIMITED)
    val running = CompletableDeferred<Unit>()
    val paused = CompletableDeferred<Unit>()
    val disposed = CompletableDeferred<Unit>()
    override suspend fun available() = true
    override suspend fun start(context: VoiceContext, offerSdp: String) = LiveCallStart("answer", this)
    override suspend fun run(onEvent: suspend (LiveCallEvent) -> Unit) {
        running.complete(Unit)
        events.receiveAsFlow().collect(onEvent)
    }
    override suspend fun reply(id: String, text: String, kind: ReplyKind) {}
    override suspend fun notify(text: String) {}
    override suspend fun pause() { paused.complete(Unit) }
    override suspend fun resume() {}
    override suspend fun end() { events.close() }
    override suspend fun dispose() { disposed.complete(Unit); events.close() }
}

val GatewayScreensTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a fresh instance preserves another instance's detached live call, watch and buffered events") {
        val call = RetainedCall()
        gateway(StreamLimits(heartbeat = 100.milliseconds), start = { TestServer.start(plugins = listOf(call)) }) {
            val token = server.pairDevice("viewer")
            val observing = stream(server.pairDevice("observer"), DeviceOperations.DevicesChanged.name)
            observing.opened()
            val source = server.client("source", deviceTools = { setOf(DeviceToolKind.Computer) },
                computer = { ComputerResult(DeviceToolStatus.Ready, screen = ComputerScreen("capture", 10, 10, screenshot = "image")) })
            within { source.connect() }
            val ref = ScreenRef("computer", server.auth.devices().single { it.name == "source" }.id)
            val a = transport(token)
            val events = Channel<ServerEvent>(Channel.UNLIMITED)
            var connection = scope.async { a.connect(onEvent = { events.send(it) }) }
            try {
                val opened = within { a.opening.first { it != null } }!!
                val session = a.call(SessionOperations.Create, AgentRef(Default))
                val watch = a.call(ScreenOperations.Watch, ScreenWatch(ref))
                val frame = within {
                    var event: ServerEvent
                    do { event = events.receive() } while (event.name != ScreenOperations.ScreenFrame.name)
                    ProtocolJson.decodeFromJsonElement(ScreenFrame.serializer(), event.payload)
                }
                assertEquals(watch.id, frame.subscription)
                val control = a.call(ScreenOperations.Control, ScreenControlRequest(ref, 0, take = true))
                val live = a.call(VoiceOperations.CallStart, LiveCallParams(Default, session.id, "offer"))
                a.call(VoiceOperations.CallPeer, LivePeerParams(live.callId, LivePeerState.Connecting))
                within { call.running.await() }
                val refused = http.get("$url/events") {
                    bearerAuth(token)
                    header(StreamEvents.ReplaceHeader, opened.opened.stream)
                }
                assertEquals(HttpStatusCode.Conflict, refused.status, "another instance cannot retire this attached stream")
                assertTrue(connection.isActive)
                assertEquals(control, a.call(ScreenOperations.List, null).single { it.ref == ref }.control)
                assertFalse(call.disposed.isCompleted)
                a.call(ScreenOperations.Ack, ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence))
                val retainedFrame = within {
                    var event: ServerEvent
                    do { event = events.receive() } while (event.name != ScreenOperations.ScreenFrame.name)
                    ProtocolJson.decodeFromJsonElement(ScreenFrame.serializer(), event.payload)
                }
                assertEquals(watch.id, retainedFrame.subscription, "the original watch still delivers frames")
                connection.cancelAndJoin()
                until(observing) { !paired(token).single { it.current }.connected }
                val b = stream(token)
                b.opened()
                assertFalse(call.disposed.isCompleted)
                assertNotNull(gateway.streams[opened.opened.stream])
                val before = gateway.streams[opened.opened.stream]!!.sequence.value
                call.events.send(LiveCallEvent.Transcript("retained", "buffered while detached", user = true))
                within { gateway.streams[opened.opened.stream]!!.sequence.first { it > before } }
                connection = scope.async { a.connect(onEvent = { events.send(it) }) }
                val resumed = within { a.opening.first { it != null && it.generation > opened.generation } }!!
                assertEquals(opened.opened.stream, resumed.opened.stream)
                assertTrue(resumed.opened.resumed)
                within {
                    while (true) {
                        val event = events.receive()
                        if (event.name == VoiceOperations.CallUpdate.name && event.payload.toString().contains("buffered while detached")) break
                    }
                }
                a.call(ScreenOperations.Ack, ScreenFrameAck(retainedFrame.subscription, retainedFrame.epoch, retainedFrame.sequence))
                a.call(VoiceOperations.CallPause, LiveCallRef(live.callId))
                within { call.paused.await() }
                assertFalse(call.disposed.isCompleted)
            } finally { connection.cancelAndJoin(); a.dispose() }
        }
    }

    test("an explicit replacement retires its detached stream and frees the watch budget") {
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val token = server.pairDevice("manager")
            transport(token).call(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Computer)))
            val viewerId = server.auth.devices().single { it.name == "manager" }.id
            server.harness.computers.connect(viewerId) { ComputerResult(DeviceToolStatus.Ready, screen = ComputerScreen("capture", 10, 10, screenshot = "image")) }
            val computer = ScreenRef("computer", viewerId)

            suspend fun <P> call(type: RequestType<P, *>, params: P, stream: String): HttpResponse = http.post("$url/operations/${type.name}") {
                bearerAuth(token)
                header(StreamEvents.StreamHeader, stream)
                setBody(ProtocolJson.encodeToString(type.params, params))
            }

            val observer = stream(server.pairDevice("observer"), DeviceOperations.DevicesChanged.name)
            observer.opened()
            val first = stream(token)
            val a = first.opened().stream
            repeat(4) { assertEquals(HttpStatusCode.OK, call(ScreenOperations.Watch, ScreenWatch(computer, thumbnail = it > 0), a).status) }
            assertEquals(HttpStatusCode.Conflict, call(ScreenOperations.Watch, ScreenWatch(computer), a).status, "the Device's four watches are spent")
            first.job.cancelAndJoin()
            until(observer) { !paired(token).single { it.name == "manager" }.connected }

            val second = RawStream(scope, http, url, token, emptyList(), replace = a)
            val b = second.opened().stream
            repeat(4) { assertEquals(HttpStatusCode.OK, call(ScreenOperations.Watch, ScreenWatch(computer, thumbnail = it > 0), b).status, "watch $it") }
            val control = call(ScreenOperations.Control, ScreenControlRequest(computer, 0, take = true), b)
            assertEquals(HttpStatusCode.OK, control.status)
            first.job.cancelAndJoin()
            second.job.cancelAndJoin()
        }
    }
}
