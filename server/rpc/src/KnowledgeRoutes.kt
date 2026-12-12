package kinuvo.server.rpc

import arrow.core.raise.context.raise
import kinuvo.protocol.knowledge.KnowledgeError
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.server.MAX_PAGE

internal fun RouteBuilder.knowledgeRoutes() = with(KnowledgeOperations) {
    bind(Search) { server.knowledge.search(it.query, it.type, it.limit.coerceIn(1, MAX_PAGE)) }
    bind(GetNote) { server.knowledge.find(it.ref) ?: raise(KnowledgeError.NoteNotFound(it.ref)) }
    bind(Changes) { server.knowledge.changes(it.limit.coerceIn(1, MAX_PAGE)) }
    bind(Undo) { server.knowledge.undo(it.changeId) }
    bind(Settings) { server.settings.knowledgeSetup() }
    bind(SaveSettings) { server.settings.saveKnowledgeSettings(it) }
    bind(Test) { server.settings.testKnowledge(it) }
}
