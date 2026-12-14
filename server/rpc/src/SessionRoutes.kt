package kinuvo.server.rpc

import arrow.core.raise.context.ensure
import kinuvo.protocol.Api
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.session.SessionError
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.AttachmentOperations
import kinuvo.protocol.session.forLegacyClient
import kinuvo.server.MAX_PAGE
import kinuvo.server.ViewSource
import kinuvo.server.forAgent
import kinuvo.server.refusing

internal fun RouteBuilder.sessionRoutes() {
    with(SessionOperations) {
        bind(List) { server.log.page(it.agentId, it.before?.value, it.limit.coerceIn(1, MAX_PAGE), it.routineId, it.favoritesOnly).bounded() }
        bind(Get) { server.log.session(it.agentId, it.sessionId) }
        bind(Subscribe, ordered = true) {
            ensure(caller.subscribes) { SessionError.Invalid("Subscribe with the ${StreamEvents.StreamHeader} header of a connected event stream") }
            server.log.subscribe(it.agentId, it.sessionId, it.after, it.limit.coerceIn(1, MAX_PAGE), caller.subscriber, it.rewrite)
        }
        bind(Unsubscribe, ordered = true) { server.log.unsubscribe(it.sessionId, caller.subscriber) }
        bind(HistoryRange) { params ->
            server.log.historyRange(params).let { page ->
                if (caller.tolerantEntries) page else page.copy(entries = page.entries.map { it.copy(entry = it.entry.forLegacyClient()) })
            }
        }
        bind(History) {
            server.log.history(it.agentId, it.sessionId, it.before, it.limit.coerceIn(1, MAX_PAGE))
                .let { page -> if (caller.tolerantEntries) page else page.map { e -> e.copy(entry = e.entry.forLegacyClient()) } }
        }
        bind(Create) { refusing { forAgent { server.dispatch.open(it.agentId) } } }
        bind(Configure) { refusing { forAgent { server.sessions.configure(it) } }.also { server.capabilitiesChanged() } }
        bind(Update) { server.sessions.update(it) }
        bind(SetHarnessOption) { refusing { server.sessions.setHarnessOption(it) } }
        bind(Capabilities) { forAgent { server.execution.sessionCapabilities(it) } }
        bind(ReviewReflection) { refusing { server.reflection.respond(forAgent { server.admin.agent(it.agentId) }, it.sessionId, it.proposalId, it.approve, it.note) } }
        bind(RespondBatch) { refusing { server.execution.respondBatch(it, caller.management, caller.deviceId) } }
        bind(Respond) { refusing { server.execution.respond(it, caller.management, caller.deviceId) } }
        bind(Sessions) { params ->
            ViewSource({ onChange ->
                val changes = server.log.onChange { if (it.agentId == params.agentId) onChange() }
                val deletions = server.log.onDeleted { agent, _ -> if (agent == params.agentId) onChange() }
                AutoCloseable { changes.close(); deletions.close() }
            },
                { server.log.page(params.agentId, null, params.limit.coerceIn(1, MAX_PAGE)).bounded() }, SessionPage::diff)
        }
    }
    with(ChatOperations) {
        bind(Send, ordered = true) { refusing { forAgent { server.dispatch.send(it, caller.surfaceCatalogs) } } }
        bind(CancelQueued, ordered = true) { refusing { server.dispatch.cancelQueued(it) } }
        bind(Stop, ordered = true) { server.dispatch.stop(it.sessionId) }
    }
    bind(AttachmentOperations.Upload) { server.uploadAttachment(it) }
    bind(AttachmentOperations.Get) { server.downloadAttachment(it) }
}
