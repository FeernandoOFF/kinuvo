package kinuvo.app

import kinuvo.protocol.connection.ConnectionDescription
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.app.connection.AppState
import kinuvo.app.connection.allows
import kinuvo.app.connection.management
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.computer.ComputerOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.operation.Capability
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val CatalogAccessTest by testSuite {
    fun catalog(granted: Set<Capability>, vararg served: kinuvo.protocol.operation.Operation<*, *>) =
        ConnectionDescription(operations = served.map { it.descriptor }, events = emptyList(), granted = granted, serverName = "Server", capabilities = ServerCapabilities("server"))

    test("allows everything until a catalog arrives") {
        assertTrue(AppState().allows(ComputerOperations.Watch))
        assertTrue(AppState().management)
    }

    test("allows only served operations whose capabilities are granted") {
        val device = AppState(catalog = catalog(setOf(Capability.Device), ComputerOperations.Watch, DeviceOperations.Paired))
        assertTrue(device.allows(DeviceOperations.Paired))
        assertFalse(device.allows(ComputerOperations.Watch))
        assertFalse(device.allows(DeviceOperations.Pairing))
        assertFalse(device.management)
        val manager = AppState(catalog = catalog(setOf(Capability.Device, Capability.Management), ComputerOperations.Watch))
        assertTrue(manager.allows(ComputerOperations.Watch))
        assertFalse(manager.allows(DeviceOperations.Paired))
        assertTrue(manager.management)
    }
}
