package kinuvo.server.rpc

import kinuvo.protocol.Api
import kinuvo.protocol.service.ServiceKind

internal fun RouteBuilder.settingsRoutes() {
    handle(Api.Service) { server.settings.serviceSetup(it.kind) }
    handle(Api.SaveService) { server.settings.saveService(it.kind, it.settings, it.secretUpdates) }
    handle(Api.TestService) { if (it.kind == ServiceKind.Notifications) server.notifications.test(it) else server.settings.testService(it) }
}
