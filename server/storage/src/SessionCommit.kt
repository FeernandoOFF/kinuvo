package kinuvo.server.storage

import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionEntryIdentity
import kinuvo.protocol.session.identity
import kinuvo.protocol.session.withWrittenAt

class SessionCommitConflict(val identity: String) : IllegalStateException("Conflicting saved Session entry '$identity'")

/** The identity a stored or incoming entry is reconciled by; null when it has none. */
internal fun SessionEntry.reconciledIdentity() = identity()?.takeUnless { this is SessionEntry.Reasoning && messageId == null }

/** Validates the entire batch before writing anything; replay may overlap any saved entries. */
internal fun missingEntries(saved: List<SessionEntry>, incoming: List<SessionEntry>): List<SessionEntry> {
    val identities = mutableMapOf<SessionEntryIdentity, SessionEntry>()
    fun remember(entry: SessionEntry): Boolean {
        val key = entry.reconciledIdentity() ?: return true
        val previous = identities[key]
        if (previous == null) identities[key] = entry
        if (previous != null && previous.withWrittenAt(null) != entry.withWrittenAt(null)) throw SessionCommitConflict("${key.type}:${key.id}")
        return previous == null
    }
    saved.forEach { remember(it) }
    return incoming.filter { remember(it) }
}
