package kinuvo.server

import kinuvo.protocol.session.SessionOperations
import arrow.core.raise.context.either
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolRequest
import kinuvo.protocol.device.DeviceToolResult
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.runtime.DeviceCall
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionUpdate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.currentTime
import kotlinx.serialization.json.JsonPrimitive

private val contacts = DeviceToolRequest(DeviceToolKind.Contacts, query = "Ada")
private val found = DeviceToolResult(DeviceToolStatus.Ready, message = "found")

/** A gateway with the phone's stream [stream] open and connected; its outbox is what the stream would send. */
private class Phone(val clients: GatewayClients, val host: RecordingHost, scope: CoroutineScope, val stream: String = "a") {
    val outbox: ReceiveChannel<ServerEvent> = clients.events(emptySet(), management = false, phone, stream).produceIn(scope)
    fun caller(stream: String? = this.stream) = clients.caller(phone, setOf(Capability.Device), stream)
    val read get() = host.receivers.getValue("phone").first

    suspend fun nextCall(): DeviceCall {
        val event = outbox.receive()
        assertEquals(StreamEvents.DeviceCall, event.name)
        return ProtocolJson.decodeFromJsonElement(DeviceCall.serializer(), event.payload)
    }

    fun answer(call: DeviceCall, generation: Long = call.generation, stream: String? = this.stream) =
        clients.answer(call.id, DeviceCallAnswer(generation, ProtocolJson.encodeToJsonElement(DeviceToolResult.serializer(), found)), phone, stream)
}

private suspend fun TestScope.connectedPhone(host: RecordingHost = RecordingHost()): Phone {
    val clients = GatewayClients(host, backgroundScope, { 0L }, ids())
    return Phone(clients, host, backgroundScope).also {
        clients.attach(phone, it.stream)
        it.caller().setDeviceTools(setOf(DeviceToolKind.Contacts))
    }
}

val GatewayDeviceCallsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a Device's tools are offered once its stream declares them, and the stream's answer completes the call") {
        with(testScope) {
            val device = connectedPhone()
            assertEquals("a", device.clients.electedStream("phone"))
            assertEquals(true, device.host.receiverActive["phone"])
            val reading = async { device.read(contacts) }
            val call = device.nextCall()
            assertEquals("device.read", call.operation)
            assertEquals(contacts, ProtocolJson.decodeFromJsonElement(DeviceToolRequest.serializer(), call.params))
            assertEquals(WireErrorCode.Forbidden, (device.answer(call, stream = "b") as Outcome.Failed).error.code, "another stream can't answer")
            assertEquals(WireErrorCode.Forbidden, (device.answer(call, stream = null) as Outcome.Failed).error.code)
            assertEquals(WireErrorCode.Conflict, (device.answer(call, generation = call.generation + 1) as Outcome.Failed).error.code)
            assertIs<Outcome.Ok<Unit>>(device.answer(call))
            assertEquals(found, reading.await())
            assertIs<Outcome.Failed>(device.answer(call), "only the first answer counts")
            assertTrue(device.clients.pendingCalls().isEmpty())
        }
    }

    test("a declaration without a stream records the tools but elects nothing") {
        with(testScope) {
            val host = RecordingHost()
            val clients = GatewayClients(host, backgroundScope, { 0L }, ids())
            clients.caller(phone, setOf(Capability.Device)).setDeviceTools(setOf(DeviceToolKind.Contacts))
            assertTrue(host.receivers.isEmpty())
            assertNull(clients.electedStream("phone"))
        }
    }

    test("a call the Device doesn't answer by its deadline fails, and a late answer is refused") {
        with(testScope) {
            val device = connectedPhone()
            val reading = async { runCatching { device.read(contacts) } }
            val call = device.nextCall()
            advanceTimeBy(61.seconds)
            assertTrue(reading.await().isFailure)
            assertEquals(WireErrorCode.NotFound, (device.answer(call) as Outcome.Failed).error.code)
        }
    }

    test("a cancelled call stops waiting, and its answer is refused") {
        with(testScope) {
            val device = connectedPhone()
            val reading = async { device.read(contacts) }
            val call = device.nextCall()
            reading.cancel()
            runCurrent()
            assertTrue(device.clients.pendingCalls().isEmpty())
            assertEquals(WireErrorCode.NotFound, (device.answer(call) as Outcome.Failed).error.code)
        }
    }

    test("the elected stream disconnecting mid-call fails the call and takes the Device's tools offline") {
        with(testScope) {
            val host = RecordingHost()
            val clients = GatewayClients(host, backgroundScope, { 0L }, ids())
            val device = Phone(clients, host, backgroundScope)
            val attached = clients.attach(phone, "a")
            device.caller().setDeviceTools(setOf(DeviceToolKind.Contacts))
            val read = device.read
            val reading = async { runCatching { read(contacts) } }
            device.nextCall()
            attached.detach()
            assertEquals("Device disconnected", reading.await().exceptionOrNull()?.message)
            assertTrue(host.receivers.isEmpty())
            assertNull(clients.electedStream("phone"))
        }
    }

    test("another stream declaring the tools takes the election, and the old stream's calls fail") {
        with(testScope) {
            val device = connectedPhone()
            val oldRead = device.read
            val reading = async { runCatching { oldRead(contacts) } }
            val oldCall = device.nextCall()
            val other = Phone(device.clients, device.host, backgroundScope, "b")
            device.clients.attach(phone, "b")
            other.caller().setDeviceTools(setOf(DeviceToolKind.Contacts))
            assertEquals("b", device.clients.electedStream("phone"))
            runCurrent()
            assertTrue(reading.isCompleted && reading.getCompleted().isFailure, "failed at once, not at its deadline")
            assertEquals(0L, currentTime)
            assertIs<Outcome.Failed>(device.answer(oldCall), "the old stream's late answer is refused")
            val newReading = async { other.read(contacts) }
            val call = other.nextCall()
            assertEquals(WireErrorCode.Forbidden, (device.answer(call) as Outcome.Failed).error.code, "the replaced stream can't answer")
            assertIs<Outcome.Ok<Unit>>(other.answer(call))
            assertEquals(found, newReading.await())
        }
    }

    test("declaring the tools again on the same stream fails its earlier calls at once") {
        with(testScope) {
            val device = connectedPhone()
            val reading = async { runCatching { device.read(contacts) } }
            val oldCall = device.nextCall()
            device.caller().setDeviceTools(setOf(DeviceToolKind.Contacts))
            runCurrent()
            assertTrue(reading.isCompleted && reading.getCompleted().isFailure)
            assertEquals(0L, currentTime)
            assertEquals(WireErrorCode.NotFound, (device.answer(oldCall) as Outcome.Failed).error.code)
        }
    }

    test("a receiver captured before its stream detaches sends nothing after it") {
        with(testScope) {
            val host = RecordingHost()
            val clients = GatewayClients(host, backgroundScope, { 0L }, ids())
            val device = Phone(clients, host, backgroundScope)
            val attachment = clients.attach(phone, device.stream)
            device.caller().setDeviceTools(setOf(DeviceToolKind.Contacts))
            val captured = device.read
            attachment.detach()
            assertTrue(runCatching { captured(contacts) }.isFailure)
            assertTrue(clients.pendingCalls().isEmpty())
            runCurrent()
            assertTrue(device.outbox.isEmpty, "the surviving stream received no call")
        }
    }

    test("backgrounding the elected stream marks the Device's tools inactive") {
        with(testScope) {
            val device = connectedPhone()
            either { device.caller().presence(active = false, viewing = null) }
            assertEquals(false, device.host.receiverActive["phone"])
            either { device.caller().presence(active = true, viewing = null) }
            assertEquals(true, device.host.receiverActive["phone"])
        }
    }

    test("a stream's Session subscriptions deliver to its outbox; a call without a stream can't subscribe") {
        with(testScope) {
            val device = connectedPhone()
            val caller = device.caller()
            assertTrue(caller.subscribes)
            assertTrue(!device.caller(stream = null).subscribes)
            val update = SessionUpdate(AgentId("default"), SessionId("s1"), SessionChange.Continued())
            assertTrue(caller.subscriber.offer(update))
            val event = device.outbox.receive()
            assertEquals(SessionOperations.Updates.name, event.name)
            assertEquals(update, ProtocolJson.decodeFromJsonElement(SessionUpdate.serializer(), event.payload))
        }
    }

    test("a stream's outbox ending ends its subscriptions and pending calls") {
        with(testScope) {
            val host = RecordingHost()
            val clients = GatewayClients(host, backgroundScope, { 0L }, ids(), eventBuffer = 1)
            val device = Phone(clients, host, backgroundScope)
            clients.attach(phone, "a")
            device.caller().setDeviceTools(setOf(DeviceToolKind.Contacts))
            val read = device.read
            val reading = async { runCatching { read(contacts) } }
            runCurrent()
            // The outbox holds the call unread, so one more event overflows it and ends the stream.
            clients.publish("x", JsonPrimitive(0), managementOnly = false)
            device.caller().subscriber.offer(SessionUpdate(AgentId("default"), SessionId("s1"), SessionChange.Continued()))
            assertTrue(reading.await().isFailure)
        }
    }
}
