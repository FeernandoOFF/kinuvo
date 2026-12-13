package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.PairedDeviceInfo
import kinuvo.protocol.device.ToolDevice
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.session.SessionId
import kinuvo.server.devices.PeerRegistry
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonPrimitive

private val phone = Credential("phone-token")

/** Records what gateway callers asked of the Server. */
private class RecordingHost : GatewayHost {
    val viewing = HashMap<SessionLog.Subscriber, SessionId>()
    var devicesChanged = 0
    var capabilitiesChanged = 0
    var watchingChanged = 0
    val disconnected = mutableListOf<String>()
    override val surfaces = SurfaceCatalogs()
    override val auth = object : PeerRegistry {
        override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = token
        override fun toolDevices() = emptyList<ToolDevice>()
        override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "phone"
        override fun paired(token: String) = listOf(PairedDeviceInfo("phone", "Phone", "2026-01-01", current = token == phone.value))
    }
    override suspend fun setViewing(holder: SessionLog.Subscriber, sessionId: SessionId?) {
        if (sessionId == null) viewing.remove(holder) else viewing[holder] = sessionId
    }
    override fun connectedDevices() = emptySet<String>()
    override fun disconnect(id: String) { disconnected += id }
    override fun devicesChanged() { devicesChanged++ }
    override fun capabilitiesChanged() { capabilitiesChanged++ }
    override suspend fun watchingChanged() { watchingChanged++ }
}

val GatewayClientsTest by testSuite {
    test("a gateway caller is the Device its token belongs to") {
        val clients = GatewayClients(RecordingHost())
        assertEquals("phone", clients.caller(phone, emptySet()).deviceId)
        assertNull(clients.caller(Credential("other"), emptySet()).deviceId)
    }

    test("presence is connected while a connection is attached, and watches a Session only in the foreground") {
        val host = RecordingHost()
        val clients = GatewayClients(host)
        val caller = clients.caller(phone, setOf(kinuvo.protocol.operation.Capability.Device))
        val session = SessionId("s1")

        caller.presence(active = true, viewing = session)
        assertEquals(Triple(false, true, null), clients.presence(phone), "a report without a stream isn't watching")
        assertTrue(host.viewing.isEmpty() && !clients.watching)

        val attached = clients.attach(phone)
        assertEquals(Triple(true, true, session), clients.presence(phone))
        assertEquals(setOf("phone"), clients.connectedDevices())
        assertEquals(listOf(session), host.viewing.values.toList())
        assertEquals(1, host.devicesChanged)
        assertEquals(1, host.watchingChanged)

        caller.presence(active = false, viewing = session)
        assertEquals(Triple(true, false, null), clients.presence(phone))
        assertTrue(host.viewing.isEmpty() && !clients.watching)
        assertEquals(2, host.watchingChanged)
        assertEquals(2, host.capabilitiesChanged)

        caller.presence(active = true, viewing = session)
        val second = clients.attach(phone)
        attached.detach()
        attached.detach()
        assertEquals(Triple(true, true, session), clients.presence(phone), "a second connection keeps it, and detaching twice counts once")

        second.detach()
        assertNull(clients.presence(phone), "the last connection drops presence")
        assertTrue(host.viewing.isEmpty() && clients.connectedDevices().isEmpty())
        assertEquals(2, host.devicesChanged)
        assertEquals(4, host.watchingChanged)

        val again = clients.attach(phone)
        assertEquals(Triple(true, true, null), clients.presence(phone), "a new connection starts in the foreground, watching nothing")
        again.detach()
    }

    test("Surface catalogs belong to the credential and go with its last connection") {
        val host = RecordingHost()
        val clients = GatewayClients(host)
        val caller = clients.caller(phone, emptySet())
        val attached = clients.attach(phone)
        val catalogs = listOf(kinuvo.protocol.surface.UiCatalog("c1"))
        caller.setSurfaceCatalogs(catalogs)
        assertEquals(catalogs, clients.caller(phone, emptySet()).surfaceCatalogs)
        attached.detach()
        assertEquals(emptyList(), clients.caller(phone, emptySet()).surfaceCatalogs)
    }

    test("events reach listeners of their family, and Management-only families only Management") {
        val clients = GatewayClients(RecordingHost())
        val device = clients.events(setOf("devices.changed", "screens.changed"), management = false)
        val manager = clients.events(setOf("screens.changed"), management = true)
        clients.publish("agents.changed", JsonPrimitive(0), managementOnly = false)
        clients.publish("screens.changed", JsonPrimitive(1), managementOnly = true)
        clients.publish("devices.changed", JsonPrimitive(2), managementOnly = false)
        assertEquals(listOf(ServerEvent("devices.changed", JsonPrimitive(2))), device.take(1).toList())
        assertEquals(listOf(ServerEvent("screens.changed", JsonPrimitive(1))), manager.take(1).toList())
    }

    test("a listener that falls behind fails instead of skipping events") {
        val clients = GatewayClients(RecordingHost(), eventBuffer = 2)
        val events = clients.events(setOf("devices.changed"), management = false)
        repeat(3) { clients.publish("devices.changed", JsonPrimitive(it), managementOnly = false) }
        assertFailsWith<IllegalStateException> { events.toList() }
    }
}
