package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.Api
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.computer.ComputerResult
import kinuvo.protocol.computer.ComputerScreen
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.protocol.device.PairedDeviceInfo
import kinuvo.protocol.device.ToolDevice
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.screen.ScreenFrame
import kinuvo.protocol.screen.ScreenFrameAck
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.screen.ScreenRef
import kinuvo.protocol.screen.ScreenStreamStatus
import kinuvo.protocol.screen.ScreenSubscription
import kinuvo.protocol.screen.ScreenWatch
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.rpc.serverRoutes
import kinuvo.testing.testSources
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.produceIn
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

private val computer = ScreenRef("computer", "source")

private val viewers = object : PeerRegistry {
    override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = device
    override fun toolDevices() = listOf(ToolDevice("source", "Computer", setOf(DeviceToolKind.Computer)))
    override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "viewer"
    override fun paired(token: String) = listOf(PairedDeviceInfo("viewer", "Viewer", "2026-01-01", current = true))
}

private class Viewer(val operations: OperationRuntime, val streams: CoroutineScope) {
    suspend fun open(stream: String): ReceiveChannel<ServerEvent> = (operations.events(emptySet(), phone, stream) as Outcome.Ok).value.produceIn(streams)

    suspend fun <P, R> invoke(type: RequestType<P, R>, params: P, stream: String?): Outcome<JsonElement> =
        operations.invoke(type.name, ProtocolJson.encodeToJsonElement(type.params, params), phone, stream)

    suspend fun watch(stream: String): ScreenSubscription =
        invoke(ScreenOperations.Watch, ScreenWatch(computer), stream).let { ProtocolJson.decodeFromJsonElement(ScreenSubscription.serializer(), (it as? Outcome.Ok ?: error("watch: $it")).value) }
}

private suspend fun ReceiveChannel<ServerEvent>.frame(): ScreenFrame {
    val event = receive()
    assertEquals(Api.ScreenFrame.name, event.name)
    return ProtocolJson.decodeFromJsonElement(ScreenFrame.serializer(), event.payload)
}

private suspend fun TestScope.withViewer(security: ConnectionSecurity = ConnectionSecurity(), block: suspend (Viewer) -> Unit) = coroutineScope {
    val harness = RuntimeFixture(sources = testSources()).runtime()
    val server = ServerRuntime(harness, viewers, serverRoutes(), executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal(), security = security)
    harness.computers.connect("source") { ComputerResult(DeviceToolStatus.Ready, screen = ComputerScreen("capture", 10, 10, screenshot = "image")) }
    server.start()
    val streams = CoroutineScope(coroutineContext + Job())
    try { block(Viewer(server.operations, streams)) }
    finally { streams.coroutineContext[Job]!!.cancelAndJoin(); server.close() }
}

val GatewayScreensTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a stream's screen watch sends frames on that stream, one more only after each acknowledgement") {
        with(testScope) {
            withViewer { viewer ->
                val outbox = viewer.open("a")
                val subscription = viewer.watch("a")
                val first = outbox.frame()
                assertEquals(subscription.id, first.subscription)
                runCurrent()
                assertTrue(outbox.isEmpty, "nothing more until the frame is acknowledged")
                val ack = ScreenFrameAck(first.subscription, first.epoch, first.sequence)
                assertIs<Outcome.Ok<*>>(viewer.invoke(ScreenOperations.Ack, ack, "a"))
                assertTrue(outbox.frame().sequence > first.sequence)
                assertEquals(WireErrorCode.NotFound, (viewer.invoke(ScreenOperations.Ack, ack, "b") as Outcome.Failed).error.code, "another stream has no such watch")
                assertIs<Outcome.Ok<*>>(viewer.invoke(ScreenOperations.Unwatch, subscription.id, "a"))
                runCurrent()
                val ended = generateSequence { outbox.tryReceive().getOrNull() }.last { it.name == Api.ScreenStatus.name }
                assertEquals(subscription.id, ProtocolJson.decodeFromJsonElement(ScreenStreamStatus.serializer(), ended.payload).subscription, "its end reaches the stream, so replay drops its frame")
            }
        }
    }

    test("watching needs a stream, and a stream's watches end with it") {
        with(testScope) {
            withViewer { viewer ->
                assertEquals(WireErrorCode.Conflict, (viewer.invoke(ScreenOperations.Watch, ScreenWatch(computer), null) as Outcome.Failed).error.code)
                assertIs<Outcome.Ok<*>>(viewer.invoke(ScreenOperations.List, null, null))

                val first = viewer.open("a")
                repeat(4) { viewer.watch("a") }
                viewer.open("b")
                assertEquals(WireErrorCode.Conflict, (viewer.invoke(ScreenOperations.Watch, ScreenWatch(computer), "b") as Outcome.Failed).error.code, "the Device's budget is spent")
                first.cancel()
                runCurrent()
                viewer.watch("b")
            }
        }
    }

    test("screen acknowledgements a minute are limited as on the WebSocket; spending the budget ends the stream") {
        with(testScope) {
            withViewer(ConnectionSecurity(screenAcksPerMinute = 3)) { viewer ->
                val outbox = viewer.open("a")
                viewer.watch("a")
                val first = outbox.frame()
                val ack = ScreenFrameAck(first.subscription, first.epoch, first.sequence)
                assertIs<Outcome.Ok<*>>(viewer.invoke(ScreenOperations.Ack, ack, "a"))
                val next = outbox.frame()
                assertIs<Outcome.Ok<*>>(viewer.invoke(ScreenOperations.Ack, ScreenFrameAck(next.subscription, next.epoch, next.sequence), "a"))
                assertEquals(WireErrorCode.Conflict, (viewer.invoke(ScreenOperations.Ack, ack, "a") as Outcome.Failed).error.code, "a duplicate is refused")
                assertEquals(WireErrorCode.Unavailable, (viewer.invoke(ScreenOperations.Ack, ack, "a") as Outcome.Failed).error.code)
                runCurrent()
                while (outbox.tryReceive().isSuccess) {}
                assertTrue(outbox.isClosedForReceive)
            }
        }
    }

    test("refused screen acknowledgements count against the invalid-message budget; spending it ends the stream") {
        with(testScope) {
            withViewer(ConnectionSecurity(messagesPerMinute = 2)) { viewer ->
                val outbox = viewer.open("a")
                val unknown = ScreenFrameAck("nobody", "epoch", 1)
                repeat(2) { assertEquals(WireErrorCode.NotFound, (viewer.invoke(ScreenOperations.Ack, unknown, "a") as Outcome.Failed).error.code) }
                assertEquals(WireErrorCode.Unavailable, (viewer.invoke(ScreenOperations.Ack, unknown, "a") as Outcome.Failed).error.code)
                runCurrent()
                while (outbox.tryReceive().isSuccess) {}
                assertTrue(outbox.isClosedForReceive)
            }
        }
    }

    test("duplicate and malformed acknowledgements spend the invalid-message budget, which resets each minute") {
        with(testScope) {
            withViewer(ConnectionSecurity(messagesPerMinute = 2)) { viewer ->
                val outbox = viewer.open("a")
                viewer.watch("a")
                val first = outbox.frame()
                val ack = ScreenFrameAck(first.subscription, first.epoch, first.sequence)
                assertIs<Outcome.Ok<*>>(viewer.invoke(ScreenOperations.Ack, ack, "a"))
                repeat(2) { assertEquals(WireErrorCode.Conflict, (viewer.invoke(ScreenOperations.Ack, ack, "a") as Outcome.Failed).error.code) }
                advanceTimeBy(1.minutes)
                assertEquals(WireErrorCode.Conflict, (viewer.invoke(ScreenOperations.Ack, ack, "a") as Outcome.Failed).error.code)
                assertEquals(WireErrorCode.InvalidParams, (viewer.operations.invoke(ScreenOperations.Ack.name, JsonNull, phone, "a") as Outcome.Failed).error.code)
                assertEquals(WireErrorCode.Unavailable, (viewer.invoke(ScreenOperations.Ack, ack, "a") as Outcome.Failed).error.code)
                runCurrent()
                while (outbox.tryReceive().isSuccess) {}
                assertTrue(outbox.isClosedForReceive)
            }
        }
    }

}
