package kinuvo.server

import arrow.core.Either
import kinuvo.protocol.screen.ScreenFrame
import kinuvo.protocol.screen.ScreenStreamStatus
import kinuvo.server.screens.Screens
import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.voice.LiveCallAnswer
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.LiveCallUpdate
import kinuvo.protocol.voice.VoiceError
import kotlinx.coroutines.CoroutineScope
import arrow.core.raise.context.either
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.surface.SurfaceError
import kinuvo.protocol.surface.UiCatalog
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.protocol.agent.AgentId
import kinuvo.server.plugin.LiveCall
import kinuvo.server.plugin.LiveCallEvent
import kinuvo.server.plugin.ReplyKind
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.PairedDeviceInfo
import kinuvo.protocol.device.ToolDevice
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.CredentialMode
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.server.execution.RemoteLinks
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.session.SessionId
import kinuvo.server.devices.PeerRegistry
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonPrimitive

internal val phone = Credential("phone-token")

/** Call ids c1, c2, … */
internal fun ids(): () -> String { var next = 0; return { "c${++next}" } }

/** Records what gateway callers asked of the Server. */
internal class RecordingHost(private val watchingGate: CompletableDeferred<Unit>? = null, override val surfaces: SurfaceCatalogs = SurfaceCatalogs()) : GatewayHost {
    var resolve: ((Credential) -> Set<Capability>?)? = null
    override fun granted(credential: Credential): Set<Capability>? {
        resolve?.let { return it(credential) }
        return super.granted(credential)
    }
    val revoked = mutableSetOf<String>()
    val waiting = CompletableDeferred<Unit>()
    val viewing = HashMap<SessionLog.Subscriber, SessionId>()
    var devicesChanged = 0
    var capabilitiesChanged = 0
    var watchingChanged = 0
    val disconnected = mutableListOf<String>()
    override val auth = object : PeerRegistry {
        override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = token
        override fun toolDevices() = emptyList<ToolDevice>()
        override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "phone"
        override fun valid(token: String) = token !in revoked
        override fun paired(token: String) = listOf(PairedDeviceInfo("phone", "Phone", "2026-01-01", current = token == phone.value))
    }
    override suspend fun setViewing(holder: SessionLog.Subscriber, sessionId: SessionId?) {
        if (sessionId == null) viewing.remove(holder) else viewing[holder] = sessionId
    }
    override fun connectedDevices() = emptySet<String>()
    override fun disconnect(id: String) { disconnected += id }
    override fun devicesChanged() { devicesChanged++ }
    override fun capabilitiesChanged() { capabilitiesChanged++ }
    val subscribers = mutableListOf<SessionLog.Subscriber>()
    val receivers = HashMap<String, Pair<DeviceRead, ComputerAct>>()
    val receiverActive = HashMap<String, Boolean>()
    override suspend fun unsubscribe(subscriber: SessionLog.Subscriber) { subscribers -= subscriber }
    override fun connectDevice(id: String, tools: Set<DeviceToolKind>, active: Boolean, read: DeviceRead, act: ComputerAct) {
        receivers[id] = read to act
        receiverActive[id] = active
    }
    override fun disconnectDevice(id: String, read: DeviceRead, act: ComputerAct) { if (receivers[id]?.first === read) receivers.remove(id) }
    var startCall: (suspend (CoroutineScope, (LiveCallSession) -> Boolean) -> LiveCallAnswer)? = null
    context(_: Raise<VoiceError>)
    override suspend fun startLiveCall(params: LiveCallParams, scope: CoroutineScope, emit: (LiveCallUpdate) -> Boolean, attach: (LiveCallSession) -> Boolean): LiveCallAnswer =
        startCall?.invoke(scope, attach) ?: raise(VoiceError.NoLiveVoice)
    override fun screens(scope: CoroutineScope, device: () -> String, emit: (ScreenFrame) -> Unit, status: (ScreenStreamStatus) -> Unit, watchable: Boolean): Screens =
        error("No screens in these tests")
    override suspend fun watchingChanged() {
        watchingChanged++
        watchingGate?.let { waiting.complete(Unit); it.await() }
    }
}

val GatewayClientsTest by testSuite {
    for (linked in listOf(false, true)) test("${if (linked) "grant" else "Device"} revocation during credential-change subscription is not missed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val links = RemoteLinks()
            val credential = if (linked) Credential(links.grant(ExposureGrant("friend", setOf(AgentId("a"))))) else phone
            var revoked = false
            val auth = object : PeerRegistry by RecordingHost().auth {
                override fun valid(token: String) = !linked && !revoked
                override val credentialChanges = MutableSharedFlow<Unit>().onSubscription {
                    revoked = true
                    if (linked) links.revoke("friend")
                }
            }
            val credentials = GatewayCredentials(auth, links)
            assertNotNull(credentials.capabilities(credential))
            val invalid = async { credentials.changes.first { credentials.capabilities(credential) == null } }
            runCurrent()
            assertTrue(invalid.isCompleted)
            invalid.await()
        }
    }

    test("ordinary event families require Device and Management families require Management", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val host = RecordingHost().also { host -> host.resolve = { setOf(Capability.Link) } }
            val clients = GatewayClients(host, backgroundScope, { 0L }, ids())
            val events = clients.events(setOf("session.changed", "devices.changed", "screens.changed"), management = false, phone, "linked").produceIn(backgroundScope)
            runCurrent()
            clients.publish("session.changed", JsonPrimitive("private session"), managementOnly = false)
            clients.publish("devices.changed", JsonPrimitive("private device"), managementOnly = false)
            clients.publish("screens.changed", JsonPrimitive("private screen"), managementOnly = true)
            runCurrent()
            assertTrue(events.tryReceive().isFailure)
            events.cancel()
        }
    }

    test("grant invalidation keeps live linked instances and drops revoked ones") {
        val links = RemoteLinks()
        val token = links.grant(ExposureGrant("friend", setOf(AgentId("a"))))
        val credential = Credential(token)
        val host = RecordingHost().also { host -> host.resolve = { c -> links.exposure(c.value)?.let { setOf(Capability.Link) } } }
        val clients = GatewayClients(host, this, { 0L }, ids())
        val attached = clients.attach(credential, "linked")
        val caller = clients.caller(credential, setOf(Capability.Link), "linked")
        assertTrue(caller.linked)
        assertNull(caller.deviceId)
        clients.invalidate()
        assertEquals(true to null, clients.presence(credential, "linked"))
        links.revoke("friend")
        clients.invalidate()
        assertNull(clients.presence(credential, "linked"))
        attached.detach()
    }

    test("cookie provenance remains visible to authorization") {
        val clients = GatewayClients(RecordingHost(), this, { 0L }, ids())
        assertTrue(clients.caller(Credential("token", CredentialMode.Cookie), setOf(Capability.Device)).browser)
        assertTrue(!clients.caller(phone, setOf(Capability.Device)).browser)
        assertEquals(Either.Left(DeviceError.BrowserCredentials), either<DeviceError, String> {
            clients.caller(Credential("token", CredentialMode.Cookie), setOf(Capability.Device)).rotateToken()
        })
    }

    test("a gateway caller is the Device its token belongs to") {
        val clients = GatewayClients(RecordingHost(), this, { 0L }, ids())
        assertEquals("phone", clients.caller(phone, emptySet()).deviceId)
        assertNull(clients.caller(Credential("other"), emptySet()).deviceId)
    }

    test("presence is per stream: a Device watches while any of its streams watches in the foreground") {
        val host = RecordingHost()
        val clients = GatewayClients(host, this, { 0L }, ids())
        val session = SessionId("s1")
        fun caller(stream: String?) = clients.caller(phone, setOf(Capability.Device), stream)
        suspend fun report(stream: String?, active: Boolean, viewing: SessionId?) = either<DeviceError, Unit> { caller(stream).presence(active, viewing) }

        assertIs<Either.Left<DeviceError>>(report(null, true, session), "a report names its stream")
        assertIs<Either.Left<DeviceError>>(report("a", true, session), "a stream that isn't connected can't report")

        val a = clients.attach(phone, "a")
        val b = clients.attach(phone, "b")
        assertEquals(setOf("phone"), clients.connectedDevices())
        assertEquals(true to null, clients.presence(phone, "b"), "a new stream starts in the foreground, watching nothing")
        report("a", true, session)
        report("b", false, null)
        assertEquals(true to session, clients.presence(phone, "a"))
        assertEquals(false to null, clients.presence(phone, "b"))
        assertTrue(clients.watching && session in host.viewing.values, "a backgrounded stream doesn't override a watching one")

        report("a", false, session)
        assertTrue(!clients.watching && host.viewing.isEmpty())
        assertTrue(host.watchingChanged > 0)

        report("a", true, session)
        a.detach()
        a.detach()
        assertNull(clients.presence(phone, "a"))
        assertTrue(host.viewing.isEmpty() && !clients.watching)
        assertEquals(setOf("phone"), clients.connectedDevices(), "stream b keeps the Device connected")
        b.detach()
        assertTrue(clients.connectedDevices().isEmpty())
    }

    test("a resumed stream that re-attaches before its dropped connection lets go keeps its presence") {
        val host = RecordingHost()
        val clients = GatewayClients(host, this, { 0L }, ids())
        val session = SessionId("s1")
        val dropped = clients.attach(phone, "a")
        either<DeviceError, Unit> { clients.caller(phone, setOf(Capability.Device), "a").presence(true, session) }
        val resumed = clients.attach(phone, "a")
        dropped.detach()
        assertEquals(true to session, clients.presence(phone, "a"))
        assertTrue(session in host.viewing.values)
        assertIs<Either.Right<Unit>>(either<SurfaceError, Unit> { clients.caller(phone, emptySet(), "a").setSurfaceCatalogs(listOf(UiCatalog("c1"))) })
        resumed.detach()
        assertNull(clients.presence(phone, "a"))
        assertTrue(host.viewing.isEmpty() && host.surfaces.forRun().isEmpty())
    }

    test("a cancelled attach leaves nothing connected") {
        val gate = CompletableDeferred<Unit>()
        val host = RecordingHost(watchingGate = gate)
        val clients = GatewayClients(host, this, { 0L }, ids())
        coroutineScope {
            val attaching = launch { clients.attach(phone, "a") }
            host.waiting.await()
            attaching.cancelAndJoin()
        }
        assertNull(clients.presence(phone, "a"))
        assertTrue(clients.connectedDevices().isEmpty() && !clients.watching)
    }

    test("Surface catalogs need a connected stream and go when it detaches") {
        val host = RecordingHost()
        val clients = GatewayClients(host, this, { 0L }, ids())
        val catalogs = listOf(UiCatalog("c1"))
        assertIs<Either.Left<SurfaceError>>(either { clients.caller(phone, emptySet()).setSurfaceCatalogs(catalogs) })
        val attached = clients.attach(phone, "a")
        either<SurfaceError, Unit> { clients.caller(phone, emptySet(), "a").setSurfaceCatalogs(catalogs) }
        assertEquals(catalogs, clients.caller(phone, emptySet(), "a").surfaceCatalogs)
        assertEquals(emptyList(), clients.caller(phone, emptySet()).surfaceCatalogs, "a call without the stream doesn't see them")
        attached.detach()
        assertEquals(emptyList(), host.surfaces.forRun())
    }

    test("a credential that goes invalid loses its streams' presence and Surface catalogs") {
        val host = RecordingHost()
        val clients = GatewayClients(host, this, { 0L }, ids())
        val attached = clients.attach(phone, "a")
        val caller = clients.caller(phone, setOf(Capability.Device), "a")
        either<SurfaceError, Unit> { caller.setSurfaceCatalogs(listOf(UiCatalog("c1"))) }
        either<DeviceError, Unit> { caller.presence(true, SessionId("s1")) }
        clients.invalidate()
        assertEquals(true to SessionId("s1"), clients.presence(phone, "a"), "a valid credential keeps them")
        host.revoked += phone.value
        clients.invalidate()
        assertNull(clients.presence(phone, "a"))
        assertTrue(host.viewing.isEmpty() && host.surfaces.forRun().isEmpty() && clients.connectedDevices().isEmpty())
        attached.detach()
        assertTrue(clients.connectedDevices().isEmpty())
    }

    test("events reach listeners of their family, and Management-only families only Management") {
        val clients = GatewayClients(RecordingHost(), this, { 0L }, ids())
        val device = clients.events(setOf("devices.changed", "screens.changed"), management = false, phone, "a")
        val manager = clients.events(setOf("screens.changed"), management = true, phone, "b")
        clients.publish("agents.changed", JsonPrimitive(0), managementOnly = false)
        clients.publish("screens.changed", JsonPrimitive(1), managementOnly = true)
        clients.publish("devices.changed", JsonPrimitive(2), managementOnly = false)
        assertEquals(listOf(ServerEvent("devices.changed", JsonPrimitive(2))), device.take(1).toList())
        assertEquals(listOf(ServerEvent("screens.changed", JsonPrimitive(1))), manager.take(1).toList())
    }

    test("a listener that falls behind fails instead of skipping events") {
        val clients = GatewayClients(RecordingHost(), this, { 0L }, ids(), eventBuffer = 2)
        val events = clients.events(setOf("devices.changed"), management = false, phone, "a")
        repeat(3) { clients.publish("devices.changed", JsonPrimitive(it), managementOnly = false) }
        assertFailsWith<IllegalStateException> { events.toList() }
    }

    test("a live call whose stream ended during its startup isn't attached, and the start fails", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val host = RecordingHost()
            val clients = GatewayClients(host, backgroundScope, { 0L }, ids())
            val events = clients.events(emptySet(), management = false, phone, "a").produceIn(backgroundScope)
            runCurrent()
            val provided = CompletableDeferred<Unit>()
            var attached: Boolean? = null
            // A provider that finishes its startup even though the stream's end cancelled it.
            host.startCall = { scope, attach ->
                withContext(NonCancellable) {
                    provided.await()
                    attached = attach(LiveCallSession(IdleCall, scope, { true }, { _, _ -> "" }, wallClock = { 0L }))
                }
                LiveCallAnswer("call", "answer")
            }
            val starting = async {
                either<VoiceError, LiveCallAnswer> { clients.caller(phone, setOf(Capability.Device), "a").startLiveCall(LiveCallParams(AgentId("agent"), SessionId("s1"), "offer")) }
            }
            runCurrent()
            events.cancel()
            runCurrent()
            provided.complete(Unit)
            runCurrent()
            assertEquals(false, attached)
            assertIs<VoiceError.CallFailed>(starting.await().leftOrNull())
        }
    }
}

private object IdleCall : LiveCall {
    override suspend fun run(onEvent: suspend (LiveCallEvent) -> Unit) {}
    override suspend fun reply(id: String, text: String, kind: ReplyKind) {}
    override suspend fun notify(text: String) {}
    override suspend fun pause() {}
    override suspend fun resume() {}
    override suspend fun end() {}
    override suspend fun dispose() {}
}
