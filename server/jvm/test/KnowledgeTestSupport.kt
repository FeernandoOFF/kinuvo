package kinuvo.server.jvm

import arrow.core.getOrElse
import arrow.core.raise.either
import kinuvo.protocol.knowledge.KnowledgeChange
import kinuvo.protocol.knowledge.KnowledgeSettings
import kinuvo.protocol.knowledge.KnowledgeSetup
import kinuvo.server.ServerSettings
import kinuvo.server.knowledge.Knowledge

internal fun ServerSettings.trySaveKnowledge(s: KnowledgeSettings) = either { saveKnowledgeSettings(s) }

/** Saves [s], throwing a declared Knowledge error as [IllegalArgumentException]. */
internal fun ServerSettings.saveKnowledge(s: KnowledgeSettings): KnowledgeSetup =
    either { saveKnowledgeSettings(s) }.getOrElse { throw IllegalArgumentException(it.message) }

internal suspend fun Knowledge.undoOrThrow(id: String): KnowledgeChange =
    either { undo(id) }.getOrElse { throw IllegalStateException(it.message) }
