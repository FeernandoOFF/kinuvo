package kinuvo.server.rpc

import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.ServiceOperations

internal fun RouteBuilder.settingsRoutes() = with(ServiceOperations) {
    bind(Settings) { server.settings.serviceSetup(it.kind) }
    bind(Save) { server.settings.saveService(it.kind, it.settings, it.secretUpdates) }
    bind(Test) { if (it.kind == ServiceKind.Notifications) server.notifications.test(it) else server.settings.testService(it) }
}
