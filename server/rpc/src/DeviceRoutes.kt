package kinuvo.server.rpc

import arrow.core.raise.context.raise
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.device.DeviceOperations

internal fun RouteBuilder.deviceRoutes() = with(DeviceOperations) {
    bind(Presence, ordered = true) { caller.presence(it.active, it.viewing) }
    bind(Tools, ordered = true) { caller.setDeviceTools(it.tools) }
    bind(RotateToken, ordered = true) { caller.rotateToken() }
    bind(Pairing) { server.auth.pairing(it.refresh, it.management) ?: raise(DeviceError.CannotPair) }
    bind(Paired) { caller.pairedDevices() }
    bind(Revoke, ordered = true) { caller.revokeDevice(it.id, requestId) }
}
