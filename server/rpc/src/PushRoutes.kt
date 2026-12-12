package kinuvo.server.rpc

import kinuvo.protocol.device.DeviceOperations

internal fun RouteBuilder.pushRoutes() {
    bind(DeviceOperations.Push) { caller.setPush(it.subscription) }
}
