package kinuvo.server.rpc

import kinuvo.protocol.Api
import kinuvo.protocol.session.AttachmentOperations
import kinuvo.protocol.session.forLegacyClient
import kinuvo.server.MAX_PAGE

internal fun RouteBuilder.sessionRoutes() {
    device(Api.Sessions) { server.log.page(it.agentId, it.before?.value, it.limit.coerceIn(1, MAX_PAGE), it.routineId) }
    device(Api.Session) { server.log.session(it.agentId, it.sessionId) }
    device(Api.Subscribe, ordered = true) { server.log.subscribe(it.agentId, it.sessionId, it.after, it.limit.coerceIn(1, MAX_PAGE), caller.subscriber, it.rewrite) }
    device(Api.Unsubscribe, ordered = true) { server.log.unsubscribe(it.sessionId, caller.subscriber) }
    device(Api.History) {
        server.log.history(it.agentId, it.sessionId, it.before, it.limit.coerceIn(1, MAX_PAGE))
            .let { page -> if (caller.tolerantEntries) page else page.map { e -> e.copy(entry = e.entry.forLegacyClient()) } }
    }
    device(Api.CreateSession) { server.dispatch.create(it.agentId) }
    handle(Api.ConfigureSession) { server.sessions.configure(it).also { server.capabilitiesChanged() } }
    device(Api.UpdateSession) { server.sessions.update(it) }
    handle(Api.SetHarnessOption) { server.sessions.setHarnessOption(it) }
    device(Api.Capabilities) { server.execution.sessionCapabilities(it) }
    device(Api.Send, ordered = true) { server.dispatch.send(it, caller.surfaceCatalogs) }
    device(Api.CancelQueued, ordered = true) { server.dispatch.cancelQueued(it) }
    device(Api.Stop, ordered = true) { server.dispatch.stop(it.sessionId) }
    bind(AttachmentOperations.Upload) { server.uploadAttachment(it) }
    bind(AttachmentOperations.Get) { server.downloadAttachment(it) }
    handle(Api.ReviewReflection) { server.reflection.respond(server.admin.agent(it.agentId), it.sessionId, it.proposalId, it.approve, it.note) }
    device(Api.Respond) { server.execution.respond(it, caller.management, caller.deviceId) }
}
