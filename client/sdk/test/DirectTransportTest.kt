@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package kinuvo.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.connection.PresenceParams
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.runtime.*
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

private class DirectRuntime : OperationRuntime, BootstrapRuntime {
    override var epoch = "epoch-1"
    override val catalog get() = emptyList<OperationDescriptor>()
    val attached = mutableSetOf<String>()
    val detached = mutableListOf<String>()
    val events = mutableMapOf<String, Channel<ServerEvent>>()
    val families = mutableMapOf<String, Set<String>>()
    val viewUpdates = Channel<Channel<ViewUpdate>>(Channel.UNLIMITED)
    val invalid = CompletableDeferred<Unit>()
    val invocations = mutableListOf<Pair<String, String?>>()
    val answers = mutableListOf<String?>()
    var release: CompletableDeferred<Unit>? = null
    var failure = false
    var valid = true
    override suspend fun capabilities(credential: Credential) = setOf(Capability.Device).takeIf { valid }
    override suspend fun bootstrap(params: BootstrapParams, credential: Credential?, peer: String?) =
        Outcome.Ok(BootstrapResult("token", description()))
    override suspend fun describe(credential: Credential, catalogMajor: Int) = Outcome.Ok(description())
    private fun description() = ConnectionDescription(serverName = "Direct", capabilities = ServerCapabilities("direct-test"), deviceId = "device", operations = catalog, events = emptyList(), granted = setOf(Capability.Device))
    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential) = invoke(operation, params, credential, null)
    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?): Outcome<JsonElement> {
        invocations += operation to stream
        if (failure) return Outcome.Failed(WireError(WireErrorCode.Unavailable, "one attempt"))
        return Outcome.Ok(JsonNull)
    }
    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> {
        val changes = Channel<ViewUpdate>(Channel.UNLIMITED)
        viewUpdates.send(changes)
        return Outcome.Ok(changes.consumeAsFlow())
    }
    override suspend fun events(names: Set<String>, credential: Credential, stream: String): Outcome<Flow<ServerEvent>> {
        families[stream] = names
        val channel = Channel<ServerEvent>(Channel.UNLIMITED)
        events[stream] = channel
        return Outcome.Ok(channel.consumeAsFlow())
    }
    override suspend fun answer(call: String, answer: DeviceCallAnswer, credential: Credential, stream: String?): Outcome<Unit> {
        answers += stream
        return Outcome.Ok(Unit)
    }
    override suspend fun attach(credential: Credential, stream: String): Attachment {
        check(attached.add(stream))
        return Attachment { release?.await(); check(attached.remove(stream)); detached += stream }
    }
    override suspend fun awaitInvalid(credential: Credential) { invalid.await() }
}

val DirectTransportTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("fresh instances isolate streams, families and Device answers and disposal detaches once") {
        with(testScope) {
            val runtime = DirectRuntime()
            val clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(100) }
            val first = DirectTransport(runtime, "token", clock = clock, dispatcher = StandardTestDispatcher(testScheduler))
            val second = DirectTransport(runtime, "token", clock = clock, dispatcher = StandardTestDispatcher(testScheduler))
            first.eventFamilies(setOf("devices.changed"))
            val received = mutableListOf<DeviceCall>()
            val events = mutableListOf<ServerEvent>()
            val one = launch { first.run(onEvent = { events += it }, onDeviceCall = { received += it }) }
            val two = launch { second.run() }
            runCurrent()
            val id = first.connectedStream.value!!
            val other = second.connectedStream.value!!
            assertNotEquals(id, other)
            assertEquals(setOf(id, other), runtime.attached)
            assertEquals(setOf("devices.changed"), runtime.families[id])
            assertEquals(emptySet(), runtime.families[other])
            runtime.events.getValue(id).send(ServerEvent("devices.changed", JsonNull))
            val call = DeviceCall("call", "device.read", 7, 1000, JsonNull)
            runtime.events.getValue(id).send(ServerEvent(StreamEvents.DeviceCall, ProtocolJson.encodeToJsonElement(DeviceCall.serializer(), call)))
            runCurrent()
            assertEquals(listOf(call), received)
            assertEquals(listOf("devices.changed"), events.map { it.name })
            val opening = first.opening.value!!
            first.answer(call, DeviceCallAnswer(7, JsonNull), opening)
            assertEquals(listOf<String?>(id), runtime.answers)
            assertFailsWith<DisconnectedException> { second.answer(call, DeviceCallAnswer(7, JsonNull), opening) }
            first.dispose()
            assertTrue(one.isCompleted)
            assertEquals(setOf(other), runtime.attached)
            assertEquals(listOf(id), runtime.detached)
            assertNull(first.connectedStream.value)
            assertFailsWith<IllegalStateException> { first.discover() }
            second.dispose()
            assertTrue(two.isCompleted)
            assertEquals(setOf(id, other), runtime.detached.toSet())
            assertEquals(2, runtime.detached.size)
        }
    }

    test("view ids stay distinct and configuration and gaps reset with fresh snapshots") {
        with(testScope) {
            val runtime = DirectRuntime()
            val transport = DirectTransport(runtime, "token", dispatcher = StandardTestDispatcher(testScheduler))
            val view = SessionOperations.Sessions
            val first = transport.watch(view, SessionListParams(AgentId("a")), SessionPage::apply)
            val second = transport.watch(view, SessionListParams(AgentId("b")), SessionPage::apply)
            assertNotEquals(first.id, second.id)
            val owner = launch { transport.run() }
            runCurrent()
            val opening = transport.opening.value!!
            var updates = runtime.viewUpdates.receive()
            val other = runtime.viewUpdates.receive()
            val empty = ProtocolJson.encodeToJsonElement(view.snapshot, SessionPage(emptyList(), false))
            updates.send(ViewUpdate.Snapshot(0, empty)); other.send(ViewUpdate.Snapshot(0, empty))
            runCurrent()
            assertNotNull(first.state.value); assertNotNull(second.state.value)
            second.close(); runCurrent()
            assertNotEquals(opening.opened.stream, transport.connectedStream.value)
            assertEquals(StreamReset.Configuration, transport.opening.value!!.reason)
            updates = runtime.viewUpdates.receive()
            updates.send(ViewUpdate.Snapshot(0, empty)); runCurrent()
            assertEquals(1, first.resets.value)
            assertFalse(transport.opening.value!!.opened.resumed)
            val prior = transport.opening.value!!
            updates.send(ViewUpdate.Delta(4, 5, JsonNull)); runCurrent()
            // Explicit connect after a gap also starts a fresh instance, rather than replaying an invalid base.
            owner.cancelAndJoin()
            val fresh = launch { transport.connect() }
            runCurrent()
            assertNotEquals(prior.opened.stream, transport.connectedStream.value)
            assertEquals(StreamReset.Gap, transport.opening.value!!.reason)
            runtime.viewUpdates.receive().send(ViewUpdate.Snapshot(0, empty)); runCurrent()
            assertEquals(2, first.resets.value)
            transport.dispose(); fresh.join()
            assertTrue(runtime.attached.isEmpty())
        }
    }

    test("background and leases replace only this instance and dispose waits for detach") {
        with(testScope) {
            val runtime = DirectRuntime()
            val transport = DirectTransport(runtime, "token", dispatcher = StandardTestDispatcher(testScheduler))
            val owner = launch { transport.run() }
            runCurrent()
            val first = transport.connectedStream.value!!
            assertFailsWith<IllegalStateException> { transport.connect() }
            transport.setActive(false); runCurrent()
            assertTrue(runtime.attached.isEmpty())
            val lease = transport.acquireConnectionLease(); runCurrent()
            assertNotEquals(first, transport.connectedStream.value)
            assertEquals(StreamReset.Background, transport.opening.value!!.reason)
            lease.close(); runCurrent()
            assertTrue(runtime.attached.isEmpty())
            transport.setActive(true); runCurrent()
            assertEquals(1, runtime.attached.size)
            val release = CompletableDeferred<Unit>().also { runtime.release = it }
            val disposed = async { transport.dispose() }; runCurrent()
            assertFalse(disposed.isCompleted)
            release.complete(Unit); runCurrent()
            disposed.await()
            assertTrue(owner.isCompleted)
            assertTrue(runtime.attached.isEmpty())
        }
    }

    test("calls stay bound and single attempt and invalidation detaches") {
        with(testScope) {
            val runtime = DirectRuntime()
            val transport = DirectTransport(runtime, "token", dispatcher = StandardTestDispatcher(testScheduler))
            assertEquals("device", transport.bootstrap(BootstrapParams("cli")).connection.deviceId)
            val owner = async { transport.connect() }
            runCurrent()
            runtime.failure = true
            assertFailsWith<KinuvoException> { transport.call(DeviceOperations.Presence, PresenceParams(false, null)) }
            assertEquals(listOf(DeviceOperations.Presence.name to transport.connectedStream.value), runtime.invocations)
            runtime.valid = false
            runtime.invalid.complete(Unit)
            runCurrent()
            assertIs<StreamEnd.Closed>(owner.await())
            assertTrue(runtime.attached.isEmpty())
            transport.dispose()
        }
    }
}
